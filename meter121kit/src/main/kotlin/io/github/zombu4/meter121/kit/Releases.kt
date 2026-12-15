// Releases of the project on GitHub (companion releases.py) and what may be installed (install.py).  Port of
// Releases.swift of the iPhone app's Meter121Kit.
//
// Firmware releases are tagged vA.B.C with firmware-<tag>.zip (2_fast/EEVBlog.bin) and its .sha256; bootloader
// releases bl-vA.B.C with bootloader-<tag>.zip (install.bin for the first install through the firmware, blimage.bin
// for an update through the bootloader); app releases ios-vA.B.C.  The network fetch is the app's;
// parsing, the image checks, the zip reader, SHA-256 and the install plan are here.

package io.github.zombu4.meter121.kit

import java.net.URI
import java.security.MessageDigest
import java.util.EnumMap

object Releases {
    const val repo = "zombu4/121GW-Open-Firmware"
    const val api = "https://api.github.com/repos/$repo/releases?per_page=100"
    fun asset(tag: String, name: String): URI = URI.create("https://github.com/$repo/releases/download/$tag/$name")
    fun pageURL(tag: String): URI = URI.create("https://github.com/$repo/releases/tag/$tag")

    const val blBase = 0x0800_0400
    const val blMax = 0x5B00
    const val blStackTop = 0x2000_C000
    const val blVectors = 73
    const val blFirmwareMax = 0x4C000         // largest firmware the two-part bootloader takes

    enum class Kind(val rawValue: String) { FIRMWARE("firmware"), BOOTLOADER("bootloader"), APP("app") }

    data class Entry(val version: Version, val tag: String, val text: String, val published: String) {
        val id: String get() = tag
    }

    /** The API's release list sorted into kinds, newest first; drafts, pre-releases and other tags left out. */
    fun parse(json: ByteArray): Map<Kind, List<Entry>> {
        val doc = try {
            Json.parse(String(json, Charsets.UTF_8))
        } catch (e: JsonException) {
            throw TransferError("the release list is not valid JSON: ${e.message}")
        }
        val list = doc as? List<*> ?: throw TransferError("the release list is not a list")
        val out = EnumMap<Kind, MutableList<Entry>>(Kind::class.java)
        for (k in Kind.entries) out[k] = mutableListOf()
        for (r in list) {
            if (r !is Map<*, *>) continue
            if ((r["draft"] as? Boolean) == true || (r["prerelease"] as? Boolean) == true) continue
            val tag = r["tag_name"] as? String ?: continue
            val published = ((r["published_at"] as? String) ?: "").take(10)
            val bl = Version.fromTag(tag, "bl-v")
            val app = Version.fromTag(tag, "ios-v")
            val fw = if (tag.startsWith("v")) Version.fromTag(tag, "v") else null
            if (bl != null) {
                // bl-v0.0.0 would install the mark B-0.00: never offered
                if (bl != Version(0, 0, 0)) out.getValue(Kind.BOOTLOADER).add(Entry(bl, tag, bl.bootloaderText, published))
            } else if (app != null) {
                out.getValue(Kind.APP).add(Entry(app, tag, app.toString(), published))
            } else if (fw != null) {
                out.getValue(Kind.FIRMWARE).add(Entry(fw, tag, fw.firmwareText, published))
            }
        }
        for (k in out.keys) out.getValue(k).sortByDescending { it.version }
        return out
    }

    internal fun u32(d: ByteArray, o: Int): Long =
        d[o].u8.toLong() or (d[o + 1].u8.toLong() shl 8) or (d[o + 2].u8.toLong() shl 16) or (d[o + 3].u8.toLong() shl 24)

    /** The checks the meter makes before it accepts a firmware file (ble/bft.s bft_finish): null or the reason. */
    fun checkImage(d: ByteArray): String? {
        if (!(d.size >= 0x124 && d.size <= 0x5A000)) return "size ${d.size} outside 292 .. 368640 bytes"
        val sp = u32(d, 0)
        val reset = u32(d, 4)
        if (sp !in 0x2000_0001L..0x2001_4000L) return fmt("initial stack pointer 0x%08X is not in the RAM", sp)
        if ((reset and 1L) == 0L || reset !in 0x0800_6000L until 0x0806_0000L) {
            return fmt("reset vector 0x%08X is not a Thumb address in 0x08006000 .. 0x0805FFFF", reset)
        }
        return null
    }

    /** The checks of a two-part bootloader image (blimage.bin, placed at 0x08000400): its vector table. */
    fun checkBootloaderImage(d: ByteArray): String? {
        if (!(d.size >= 4 * blVectors && d.size <= blMax)) {
            return "size ${d.size} outside ${4 * blVectors} .. $blMax bytes (the vector table alone is ${4 * blVectors})"
        }
        if (u32(d, 0) != blStackTop.toLong()) {
            return fmt("initial stack pointer 0x%08X is not the two-part bootloader's 0x%08X", u32(d, 0), blStackTop)
        }
        for (i in 1 until blVectors) {
            val w = u32(d, 4 * i)
            if ((w and 1L) == 0L || w !in blBase.toLong() until (blBase + d.size).toLong()) {
                return fmt("vector %d (0x%08X) is not a Thumb address inside the image placed at 0x%08X", i, w, blBase)
            }
        }
        return null
    }

    /** The checks the firmware makes before a first bootloader install (ble/bft.s bft_install). */
    fun checkInstall(d: ByteArray): String? {
        if (!(d.size >= 0x580 && d.size <= 0x6000 && d.size % 128 == 0)) {
            return "install file of ${d.size} bytes: 0x580 .. 0x6000 in whole half-pages expected"
        }
        val sp = u32(d, 0)
        val reset = u32(d, 4)
        if (sp !in 0x2000_0001L..0x2000_C000L || (reset and 1L) == 0L || reset !in 0x0800_0000L until 0x0800_0400L) {
            return "the starter part has no valid vector table"
        }
        if (u32(d, 0x400) != 0x3248_4C42L) return "no bootloader header after the starter"
        return null
    }
}

// MARK: SHA-256 (FIPS 180-4)

object SHA256 {
    /** The 32 bytes of the SHA-256 digest of data (the JVM's MessageDigest; the Swift kit has its own so it needs no CryptoKit). */
    fun hash(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hex(data: ByteArray): String = hash(data).joinToString("") { fmt("%02x", it.u8) }
}

// MARK: zip reader (the release archives: stored or deflated members)

class ZipReader(private val data: ByteArray, private val inflate: Inflate?) {
    class Member(
        val name: String, internal val method: Int, internal val compressed: Long, internal val size: Long,
        internal val offset: Long, internal val crc: Long,
    )

    val members: List<Member>

    private fun u16(d: ByteArray, o: Int): Int = d[o].u8 or (d[o + 1].u8 shl 8)

    init {
        // end of central directory: the last "PK\5\6" within the final 64 KiB + 22 bytes
        var eocd = -1
        var i = data.size - 22
        while (i >= maxOf(0, data.size - 65_557)) {
            if (data[i].u8 == 0x50 && data[i + 1].u8 == 0x4B && data[i + 2].u8 == 5 && data[i + 3].u8 == 6) {
                eocd = i
                break
            }
            i -= 1
        }
        if (eocd < 0) throw TransferError("not a zip archive")
        val count = u16(data, eocd + 10)
        var p = Releases.u32(data, eocd + 16)
        val out = ArrayList<Member>()
        for (n in 0 until count) {
            if (!(p + 46 <= data.size && Releases.u32(data, p.toInt()) == 0x0201_4B50L)) throw TransferError("zip directory damaged")
            val q = p.toInt()
            val method = u16(data, q + 10)
            val crc = Releases.u32(data, q + 16)
            val csize = Releases.u32(data, q + 20)
            val size = Releases.u32(data, q + 24)
            val nlen = u16(data, q + 28)
            val xlen = u16(data, q + 30)
            val clen = u16(data, q + 32)
            val local = Releases.u32(data, q + 42)
            if (!(q + 46 + nlen <= data.size)) throw TransferError("zip directory damaged")
            val name = String(data, q + 46, nlen, Charsets.UTF_8)
            out.add(Member(name, method, csize, size, local, crc))
            p += (46 + nlen + xlen + clen).toLong()
        }
        members = out
    }

    val names: List<String> get() = members.map { it.name }

    fun read(name: String): ByteArray {
        val m = members.firstOrNull { it.name == name } ?: throw TransferError("$name is not in the archive")
        val o = m.offset
        if (!(o + 30 <= data.size && Releases.u32(data, o.toInt()) == 0x0403_4B50L)) throw TransferError("zip entry $name damaged")
        val start = o + 30 + u16(data, o.toInt() + 26) + u16(data, o.toInt() + 28)
        if (!(start + m.compressed <= data.size)) throw TransferError("zip entry $name cut off")
        val raw = data.copyOfRange(start.toInt(), (start + m.compressed).toInt())
        val out: ByteArray = when (m.method) {
            0 -> raw
            8 -> inflate?.invoke(raw, m.size.toInt()) ?: throw TransferError("zip entry $name does not unpack")
            else -> throw TransferError("zip entry $name: method ${m.method} not supported")
        }
        if (!(out.size.toLong() == m.size && CRC32.checksum(out) == m.crc)) throw TransferError("zip entry $name: CRC-32 wrong")
        return out
    }
}

// MARK: what may be installed (companion install.py)

data class MeterFacts(
    val connected: Boolean,
    val firmware: Version?,
    val bootloader: String?,          // "EEV", "B-A.BC" or null
    val inUpdateMode: Boolean,
) {
    val twoPart: Version? get() = Version.fromMeterText(bootloader, prefix = 'B')

    /** Through the two-part bootloader's update mode, or the SD card (page Ld-bt, then EEVblog's bootloader keys). */
    val bluetoothRoute: Boolean get() = inUpdateMode || twoPart != null
}

data class InstallPlan(
    val kind: Releases.Kind,
    var label: String,
    val tag: String?,
    val custom: Boolean,
    var relation: Relation,
    var refusal: String? = null,
    var needsMeter: Boolean = false,
    var needsConfirm: Boolean = false,
    val warnings: MutableList<String> = mutableListOf(),
) {
    enum class Relation(val rawValue: String) { NEWER("newer"), SAME("same"), OLDER("older"), UNKNOWN("unknown"), CUSTOM("custom") }

    companion object {
        const val word = "INSTALL"

        internal val firstInstallMin = Version(1, 0, 3)
        internal val fwFeatures: List<Pair<Version, String>> = listOf(
            Version(1, 0, 3) to "F-1.03: the meter answers the bootloader question and the Bluetooth request to restart into the bootloader's update mode. Older firmware does not: the app cannot tell which bootloader the meter has, and the next update goes through the SD card (page Ld-bt, then MEM + HOLD at power-on and SETUP).",
            Version(1, 0, 4) to "F-1.04: exFAT cards, long file names and the card format page Fr. Older firmware does not list them: a card formatted as exFAT may not be readable.",
            Version(1, 1, 2) to "F-1.12: card sessions run on the PLL clock. Before, block writes to some cards stopped with a transmit underrun (GitHub issue 5).",
            Version(1, 1, 5) to "F-1.15: the extended diagnosis (the meter counts the errors of its Bluetooth line); the report loses that section.",
            Version(1, 1, 6) to "F-1.16: the setting HUnt (capacitance anti-hunting). An older firmware ignores the stored value and the settings page does not show the row.",
            Version(1, 1, 7) to "F-1.17: the meter-clock measurement in the report and the button Leave page Ld (without it a key press on the meter is needed to leave the page Ld-bt).",
            Version(1, 1, 8) to "F-1.18: the setting auto power-off time and waking from power-off with a key with Bluetooth kept. An older firmware ignores the stored time.",
            Version(1, 1, 9) to "F-1.19: careful mode for meters with the old BLE112 Bluetooth module. Without it such a meter shows damaged readings and card lists or downloads can fail (GitHub issues 9 and 14).",
            Version(1, 2, 0) to "F-1.20: bar-graph fixes (GitHub issues 19 and 17). An older firmware has those faults again.",
            Version(1, 2, 1) to "F-1.21: the setting CHIrP (diode contact chirp). An older firmware ignores the stored value and the settings page does not show the row.",
            Version(1, 2, 2) to "F-1.22: the two SETUP walks, and Bluetooth on after an update over Bluetooth with bootloader 1.1.4 (GitHub issues 24 and 23). Older firmware starts with Bluetooth off after an update: hold PEAK so the app can reconnect.",
            Version(1, 3, 3) to "F-1.33: the continuity codes DNUSr and UPUSr with a threshold of your own (page th) and its hysteresis (page HY). An older firmware reads the codes 16 and 17 as DN 30 and ignores the stored threshold and hysteresis.",
        )
        internal val blFeatures: List<Pair<Version, String>> = listOf(
            Version(1, 1, 0) to "B-1.10: reads exFAT cards for the card update. An older bootloader reads FAT12/16/32 only.",
            Version(1, 1, 1) to "B-1.11: SD driver with the card start-up fixes (IMP-34).",
            Version(1, 1, 2) to "B-1.12: SD driver with the fix OF-66 (sector reads into buffers that are not a multiple of 4 landed 1 to 3 bytes off).",
            Version(1, 1, 3) to "B-1.13: the card update reads the card at the card-session clock (PLL 32 MHz, IMP-41).",
        )
        internal const val eepromNote = "The transfer and the bootloader do not write the meter's data EEPROM (calibration, serial number, options)."

        internal fun between(t: List<Pair<Version, String>>, low: Version?, high: Version?): List<String> =
            t.filter { (low == null || it.first > low) && (high == null || it.first <= high) }.map { it.second }

        /** The plan to install `release` or a file of the user's own (`customName`, `customSize`) as `kind`. */
        fun make(
            kind: Releases.Kind, meter: MeterFacts, release: Releases.Entry? = null,
            customName: String? = null, customSize: Int = 0, newest: Version? = null,
        ): InstallPlan {
            val custom = customName != null
            val current = if (kind == Releases.Kind.FIRMWARE) meter.firmware else meter.twoPart
            val p = InstallPlan(
                kind = kind, label = customName ?: release?.text ?: "?", tag = release?.tag, custom = custom,
                relation = Relation.CUSTOM,
            )
            if (release != null) {
                p.relation = if (current == null) Relation.UNKNOWN
                else if (release.version > current) Relation.NEWER
                else if (release.version == current) Relation.SAME
                else Relation.OLDER
            }
            if (!meter.connected) {
                p.needsMeter = true
                p.refusal = "no meter connected: connect the meter (its firmware and bootloader decide what can be installed)"
                return p
            }
            if (kind == Releases.Kind.FIRMWARE) {
                if (custom && meter.bluetoothRoute && customSize > Releases.blFirmwareMax) {
                    p.refusal = "the file has $customSize bytes; the two-part bootloader takes firmware images of at most ${Releases.blFirmwareMax} bytes"
                }
            } else if (meter.bootloader == "EEV") {
                if (custom) {
                    p.refusal = "a bootloader file of your own is not sent to a meter that still has EEVblog's bootloader: the first install writes the starter at the start of flash once and never again, and a starter cannot be checked here and cannot be put back without a programming probe. Install a release of the project first."
                } else if (meter.firmware == null || meter.firmware < firstInstallMin) {
                    p.refusal = "the first bootloader install needs firmware ${firstInstallMin.firmwareText} or newer on the meter: update the firmware first"
                }
            } else if (meter.twoPart == null) {
                p.refusal = "the meter does not say which bootloader it has (firmware older than ${firstInstallMin.firmwareText} does not answer the question): a bootloader is not sent"
            }
            if (p.refusal != null) return p
            if (custom) {
                p.needsConfirm = true
                if (kind == Releases.Kind.FIRMWARE) {
                    p.warnings.addAll(
                        listOf(
                        "This is a file of your own, not a release of the project. The app checked what the meter checks as well (size, initial stack pointer, reset vector); it cannot tell which firmware this is, which version, or that it works on this meter.",
                        "Firmware without the project's Bluetooth functions (page Ld-bt, the restart into update mode; for example EEVblog's own v2.05) cannot be updated again over Bluetooth. The SD card route stays: EEVBlog.bin in the card's root, MEM + HOLD at power-on, then SETUP.",
                        "Firmware of another origin need not follow the project's rules for the data EEPROM: it can change the calibration, the serial number and the options. Keep the backup of the calibration (cal.bin on the card) first.",
                    ))
                } else {
                    p.warnings.addAll(
                        listOf(
                        "This is a file of your own, not a release of the project. The app checked that it has the vector table of the two-part bootloader and a size it accepts; the bootloader itself checks only length and CRC-32 of this kind of file, and the starter installs and starts what it finds.",
                        "If the new bootloader never confirms its start, the starter puts the previous one back at the next start (take the batteries out and put them back). A bootloader that starts but cannot receive over Bluetooth stays: then only the card update (MEM + HOLD at power-on, then SETUP) works.",
                    ))
                }
                p.warnings.add(eepromNote)
                return p
            }
            val target = release?.version ?: return p
            val older = p.relation == Relation.OLDER
            val unsure = p.relation == Relation.UNKNOWN && newest != null && target != newest
            if (!(older || unsure)) return p
            p.needsConfirm = true
            if (kind == Releases.Kind.FIRMWARE) {
                p.warnings.add(
                    if (older) {
                        "${p.label} is older than the ${current!!.firmwareText} on the meter. Going back to an older firmware can break things the newer one set up or relies on:"
                    } else {
                        "The app does not know which firmware the meter has, so it cannot tell whether ${p.label} is older. An older firmware can break things a newer one set up or relies on:"
                    },
                )
                val f = between(fwFeatures, target, current)
                p.warnings.addAll(if (f.isEmpty()) listOf("  (no feature of the list lies between the two versions)") else f.map { "  $it" })
                p.warnings.add("Settings that a newer firmware keeps in bytes an older one does not use are ignored by the older firmware.")
            } else {
                p.warnings.add(
                    if (older) {
                        "${p.label} is older than the ${current!!.bootloaderText} on the meter. An older bootloader lacks what the newer ones added to the card update (MEM + HOLD at power-on, then SETUP):"
                    } else {
                        "The meter still has EEVblog's bootloader, so this installs the two-part bootloader for the first time, and ${p.label} is not the newest release (${newest!!.bootloaderText}). An older bootloader lacks what the newer ones added to the card update:"
                    },
                )
                p.warnings.addAll(between(blFeatures, target, current).map { "  $it" })
                if (meter.bootloader == "EEV") p.warnings.add("The first install writes the starter at the start of flash, once and never again.")
                p.warnings.add("The older bootloader is installed like a new one: the starter copies it at the next start (the display stays blank for about a second). If it does not start, the starter puts the previous bootloader back at the next start (take the batteries out and put them back).")
            }
            p.warnings.add(eepromNote)
            return p
        }
    }
}

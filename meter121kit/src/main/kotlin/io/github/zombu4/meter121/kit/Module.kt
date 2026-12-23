// Our firmware of the BLE112 module (ble-module): its state and settings characteristics, the meter's answers for the
// module (key codes 0xB3, 0xBC, 0xBD; STATUS 120 and 125 of page Ld) and the checks of a module firmware file.  Port of
// the companion's module.py.
//
// The meter side is firmware F-1.51 built with BLE_BAUD_PROBE = 1 (ble/blewrite.s bb_speed, ble/commands.s 0xBD); the
// release build answers no 0xBD, and the app then offers neither a speed change nor a firmware install.

package io.github.zombu4.meter121.kit

class ModuleError(message: String) : Exception(message)

object Module {
    const val ownSettings = "a1210003-5f2e-4b0a-9d61-7c3a86e2f410"   // power, speed, name (ble-module src/att.c H_SETTINGS)

    const val followCode = 0xBD                    // key code: does this meter follow the module's settings and write its firmware
    const val backupCode = 0xB3                    // key code: the module's flash to 0:BLE112.BIN (the backup)
    const val writeCode = 0xBC                     // key code: pages 0..62 of the module from 0:BLEF.BIN
    val followMin = Version(1, 5, 1)               // the first meter firmware that knows 0xBD (older ones take it as a remote key)

    /** Page Ld START kind: 0:BLEF.BIN (BLE_BAUD_PROBE = 1 only; not the update mode's Transfer.kindBootloader, which
     *  has the same number on another link state). */
    const val kindModule = 2
    const val backupName = "BLE112.BIN"
    const val imageName = "BLEF.BIN"
    const val statusReadOut = 120                  // low byte the read-out result, high byte the run counter (bd_runs)
    const val statusWrite = 125                    // low byte the write result, high byte the pages (bw_page)
    const val readOutDone = 1
    val writeDone = setOf(32, 34)                  // written and read back equal; already equal

    const val flashSize = 0x20000
    const val page62 = 0x1F000
    const val page63 = 0x1F800
    const val recordSize = 36
    const val recordSlots = 56
    private val mark = bytesOf(0x5A, 0xA5, 0xC3, 0x3C)

    const val nameMax = 18
    const val powerAuto = 0xFF
    val speeds = listOf(19_200, 115_200)           // the settings byte is the index

    val attErrors: Map<Int, String> = mapOf(0x0D to "the settings have a wrong length", 0x80 to "a value is out of its range")

    /** The text for a refused settings write: [reason] and the module's two ATT error codes with their meaning. */
    fun settingsRefused(reason: String): String = "the module refused the settings ($reason); its codes: " +
        attErrors.entries.sortedBy { it.key }.joinToString { fmt("0x%02X ", it.key) + it.value }

    /** Added to the error when a speed change does not end with the meter and the module at the new speed. */
    const val speedLost = "switch Bluetooth off and on at the meter (long PEAK twice): the meter then reads the module's " +
        "speed again"

    val errorNames = listOf(
        "waits that ran out", "radio program restarts", "radio task errors", "radio errors", "impossible frames",
        "wrong control frames", "wrong L2CAP frames", "framing errors from the meter", "bytes lost: buffer full",
        "bytes from the meter with no phone", "bytes for the meter dropped after 5 s", "failed settings writes",
    )

    /** Bluetooth Core error codes (Vol 1 Part F) as the module reports the end of the last link (ble-module src/link.c). */
    val endReasons: Map<Int, String> = mapOf(
        0 to "none yet", 0x08 to "connection timeout", 0x13 to "ended by the phone or computer",
        0x16 to "ended by the module", 0x1F to "radio fault", 0x28 to "instant passed", 0x3E to "never connected",
    )

    private val readOutTexts: Map<Int, String> = mapOf(
        0 to "never run", 1 to "backup written", 2 to "not a CC2540", 3 to "debug locked", 4 to "card error",
        5 to "no answer from the module (are its debug wires fitted?)", 6 to "refused (Bluetooth off or page Ld shown)",
        7 to "unknown flash size", 8 to "refused: a write marker (BLEF.RUN or BLEW.RUN) is on the card",
    )
    private val writeTexts: Map<Int, String> = mapOf(
        1 to "done", 2 to "not a CC2540", 3 to "debug locked", 4 to "card error", 5 to "no answer", 6 to "refused",
        14 to "battery too low", 19 to "erase failed", 20 to "erase stopped", 21 to "write failed", 22 to "write stopped",
        24 to "read back differs", 25 to "not read back", 26 to "flash busy", 27 to "BLE112.BIN missing or wrong on the card",
        29 to "page 63 of the file is not that of this module", 30 to "a page read back differs",
        31 to "BLEF.BIN missing or not 131072 bytes", 32 to "written and read back equal", 34 to "already equal",
        35 to "the module is locked", 36 to "page 63 refused", 37 to "both write markers on the card", 38 to "address check",
    )

    fun readOutText(code: Int): String = readOutTexts[code] ?: "code $code"
    fun writeText(code: Int): String = writeTexts[code] ?: "code $code"

    val stoppedAfterErase: Set<Int> = (19..25).toSet() + 30

    const val recovery = "The write stopped after the module was erased, so its Bluetooth stays off.  The meter repeats the " +
        "write only when it starts from a reset: take the batteries out and put them back.  BLEF.BIN, BLEF.RUN and " +
        "BLE112.BIN must stay on the card (no BLEW.RUN).  If the module does not come back with the written image, " +
        "copy your backup onto the card with a card reader as BLEF.BIN, keep BLE112.BIN and BLEF.RUN there, and take the batteries out " +
        "and in again."
    const val notRun = "the meter did not run the step, or it restarted in between; read the module page again"

    /** CRC-16 (poly 0x1021, init 0xFFFF), as ble-module src/flash.c and tools/mkimage.py. */
    fun crc16(data: ByteArray, from: Int = 0, to: Int = data.size): Int = Frames.crc16(data, from, to)

    // MARK: state and settings

    data class Counter(val name: String, val count: Int)

    data class State(
        val reset: Int, val end: Int, val endText: String, val power: Int, val rssi: Int?, val uartFault: Int,
        val speed: Int?, val counters: List<Counter>, val version: String,
    )

    /** The state characteristic (ble-module src/att.c load_state, format 2); ModuleError when it is not that. */
    fun parseState(raw: ByteArray): State {
        if (raw.size < 8 || raw[0].u8 != 2 || raw.size < 8 + 2 * raw[7].u8 + 6) {
            throw ModuleError("the module state is not format 2 (${raw.size} bytes)")
        }
        val n = raw[7].u8
        val counters = (0 until n).map {
            Counter(errorNames.getOrNull(it) ?: "counter $it", raw[8 + 2 * it].u8 or (raw[9 + 2 * it].u8 shl 8))
        }
        val end = raw[2].u8
        return State(
            reset = raw[1].u8, end = end, endText = endReasons[end] ?: fmt("code 0x%02X", end), power = raw[3].u8,
            rssi = if (raw[4].u8 == 0x80) null else raw[4].u8 - 103, uartFault = raw[5].u8,
            speed = speeds.getOrNull(raw[6].u8), counters = counters,
            version = String(raw, 8 + 2 * n, 6, Charsets.US_ASCII),
        )
    }

    /** The settings; [power] 0..15 or [powerAuto], [speed] in baud. */
    data class Settings(val power: Int, val speed: Int, val name: String)

    /** The name as bytes: 1 to [nameMax] printable ASCII characters; ModuleError otherwise. */
    fun checkName(name: String): ByteArray {
        if (name.length !in 1..nameMax || name.any { it.code < 0x20 || it.code >= 0x7F }) {
            throw ModuleError("the name must be 1 to $nameMax printable ASCII characters")
        }
        return name.toByteArray(Charsets.US_ASCII)
    }

    /** The bytes written to [ownSettings]: power (0..15, or [powerAuto]), speed index, name. */
    fun encodeSettings(power: Int, speed: Int, name: String): ByteArray {
        if (power != powerAuto && power !in 0..15) throw ModuleError("the transmit power must be 0 to 15 or auto")
        if (speed !in speeds) throw ModuleError("the speed must be 19200 or 115200")
        return bytesOf(power, speeds.indexOf(speed)) + checkName(name)
    }

    fun decodeSettings(raw: ByteArray): Settings {
        if (raw.size < 3 || raw.size - 2 > nameMax || raw[1].u8 >= speeds.size || !(raw[0].u8 <= 15 || raw[0].u8 == powerAuto)) {
            throw ModuleError("the module settings are not readable (${raw.size} bytes)")
        }
        return Settings(raw[0].u8, speeds[raw[1].u8], String(raw, 2, raw.size - 2, Charsets.US_ASCII))
    }

    // MARK: firmware files

    /** 1 + speed index of a good settings record (ble-module src/flash.c record_good), 0 when it is not good. */
    fun recordGood(rec: ByteArray): Int {
        if (rec.size != recordSize || rec[0].u8 != 24 || rec[1].u8 != 1 || !rec.copyOfRange(32, 36).contentEquals(mark)) return 0
        if (crc16(rec, 0, 28) != (rec[28].u8 or (rec[29].u8 shl 8))) return 0
        if (!(rec[4].u8 <= 15 || rec[4].u8 == powerAuto) || rec[5].u8 > 1 || rec[6].u8 !in 1..nameMax) return 0
        return rec[5].u8 + 1
    }

    /** An image of our module firmware: the mark of the first record and a good settings record in page 62. */
    fun isOurImage(data: ByteArray): Boolean {
        if (data.size != flashSize || !data.copyOfRange(page62 + 32, page62 + 36).contentEquals(mark)) return false
        return (0 until recordSlots).any {
            recordGood(data.copyOfRange(page62 + it * recordSize, page62 + (it + 1) * recordSize)) != 0
        }
    }

    /** What an install writes: our firmware, or a backup of this module. */
    enum class ImageKind { IMAGE, RESTORE }

    class Install(val kind: ImageKind, val bytes: ByteArray)

    /**
     * What to send when the meter is to write [data] over the module whose fresh read-out is [backup]: IMAGE for our
     * firmware, RESTORE for a backup of this module; ModuleError with the reason otherwise.  The meter writes pages
     * 0..62 only and refuses a file whose page 63 is not the module's (blewrite.s bwf_core, result 29).  Page 63 holds
     * the module's own address and lock bits: an image of ours made by tools/mkimage.py leaves it 0xFF, so the backup's
     * page 63 is put into the bytes sent; any other file must hold this module's page 63 already (a backup of its
     * original or of an earlier firmware).
     */
    fun installCheck(data: ByteArray, backup: ByteArray): Install {
        if (data.size != flashSize) {
            throw ModuleError("the file has ${data.size} bytes; a module firmware file has $flashSize")
        }
        if (backup.size != flashSize) {
            throw ModuleError("the backup of this module has ${backup.size} bytes, not $flashSize")
        }
        val ours = isOurImage(data)
        if (ours && (page63 until flashSize).all { data[it] == 0xFF.toByte() }) {
            return Install(ImageKind.IMAGE, data.copyOfRange(0, page63) + backup.copyOfRange(page63, flashSize))
        }
        if (!data.copyOfRange(page63, flashSize).contentEquals(backup.copyOfRange(page63, flashSize))) {
            throw ModuleError("page 63 of the file is not that of this module (its address and lock bits): the meter would refuse it")
        }
        return Install(if (ours) ImageKind.IMAGE else ImageKind.RESTORE, data.copyOf())
    }

    // MARK: the meter's status values

    /** (run counter, result) of a STATUS 120 / 125 value. */
    fun statusParts(value: Int): Pair<Int, Int> = Pair((value shr 8) and 0xFF, value and 0xFF)

    /** True when the run counter of STATUS 120 moved on by exactly one. */
    fun ran(before: Int, after: Int): Boolean = statusParts(after).first == ((statusParts(before).first + 1) and 0xFF)
}

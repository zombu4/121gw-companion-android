// Versions of the meter's firmware and bootloader, and which features each brings.  Port of Versions.swift of the iPhone
// app's Meter121Kit.  (companion app.py *_MIN_VERSION, releases.py).  The meter shows its firmware as F-A.BC (release tag
// vA.B.C) and the two-part bootloader as B-A.BC (tag bl-vA.B.C); "EEV" is EEVblog's original bootloader.

package io.github.zombu4.meter121.kit

data class Version(val a: Int, val b: Int, val c: Int) : Comparable<Version> {
    override fun compareTo(other: Version): Int =
        if (a != other.a) a.compareTo(other.a) else if (b != other.b) b.compareTo(other.b) else c.compareTo(other.c)

    /** "A.B.C". */
    override fun toString(): String = "$a.$b.$c"

    val firmwareText: String get() = "F-$a.$b$c"
    val bootloaderText: String get() = "B-$a.$b$c"

    /** The version word of an update START: it becomes the bootloader mark the firmware reports (B-A.BC). */
    val markWord: Int get() = (a shl 16) or (b shl 8) or c

    fun has(f: Feature): Boolean = this >= f.since

    companion object {
        /** B-1.15: packed transfers in the two-part bootloader's update mode. */
        val packedBootloader = Version(1, 1, 5)

        /** (A, B, C) from "F-A.BC" (firmware) or "B-A.BC" (bootloader). */
        fun fromMeterText(text: String?, prefix: Char = 'F'): Version? {
            if (text == null || text.length != 6) return null
            if (text[0] != prefix || text[1] != '-' || text[3] != '.') return null
            val a = text[2].digitToIntOrNull() ?: return null
            val b = text[4].digitToIntOrNull() ?: return null
            val c = text[5].digitToIntOrNull() ?: return null
            return Version(a, b, c)
        }

        /** The version for the bootloader mark from "B-A.BC" (ASCII digits only); null for anything else and for B-0.00,
         *  which as a mark makes the meter report B-0.00 (2026-12-13). */
        fun bootloaderMark(text: String?): Version? {
            if (text == null || text.any { it.code > 0x7F }) return null
            val v = fromMeterText(text, prefix = 'B') ?: return null
            return if (v == Version(0, 0, 0)) null else v
        }

        /** From a release tag "vA.B.C" / "bl-vA.B.C" / "companion-vA.B.C". */
        fun fromTag(tag: String, prefix: String): Version? {
            if (!tag.startsWith(prefix)) return null
            val parts = tag.substring(prefix.length).split(".")
            if (parts.size != 3) return null
            val a = parts[0].toIntOrNull() ?: return null
            val b = parts[1].toIntOrNull() ?: return null
            val c = parts[2].toIntOrNull() ?: return null
            if (prefix != "companion-v" && (a > 9 || b > 9 || c > 9 || parts.any { it.length != 1 })) return null
            return Version(a, b, c)
        }
    }
}

/** What the connected firmware can do, by the first version that brought it. */
enum class Feature {
    BOOTLOADER_VERSION,   // F-1.03: key code 0x92, answer F7
    EXTENDED_DIAGNOSIS,   // F-1.15: key codes 0x93..0x95, STATUS 40..48
    HUNT,                 // F-1.16: setting 0x020 bit 4 (HUnt)
    CLOCK_MEASUREMENT,    // F-1.17: key code 0x96, frame FA, STATUS 49..55
    LEAVE_LD,             // F-1.17: page Ld request LEAVE
    CAREFUL,              // F-1.19: key codes 0x97 / 0x98, LIST max, CHUNK len
    QUIET,                // F-1.24: buzzer value qUiEt
    LINK_ADAPT,           // F-1.25: reading rate, settings in pages
    HEARTBEAT,            // F-1.26: 0xFE / 0xFD watch
    LINK2,                // F-1.31: link 2 blocks (key codes 0xA8, 0xAA..0xB2)
    PACKED,               // F-1.32: READZ and packed page Ld transfers
    USER_CONTINUITY,      // F-1.33: continuity codes 16 / 17, settings 0x02D and 0x02F
    METER_API,            // F-1.33: WHERE 0x1B, SHOW 0x1C, settings GET / PUT on every screen (ble/bfapi.s)
    READ_STALL,           // F-1.39: STATUS 56, card read stalls ended with CMD12 (sd/diskio.s)
    CLAMP;                // F-1.35: setting 0x020 bits 7..5 (CLP), clamp code in status byte 13 (issue 39)

    val since: Version
        get() = when (this) {
            BOOTLOADER_VERSION -> Version(1, 0, 3)
            EXTENDED_DIAGNOSIS -> Version(1, 1, 5)
            HUNT -> Version(1, 1, 6)
            CLOCK_MEASUREMENT, LEAVE_LD -> Version(1, 1, 7)
            CAREFUL -> Version(1, 1, 9)
            QUIET -> Version(1, 2, 4)
            LINK_ADAPT -> Version(1, 2, 5)
            HEARTBEAT -> Version(1, 2, 6)
            LINK2 -> Version(1, 3, 1)
            PACKED -> Version(1, 3, 2)
            USER_CONTINUITY, METER_API -> Version(1, 3, 3)
            CLAMP -> Version(1, 3, 5)
            READ_STALL -> Version(1, 3, 9)
        }
}

/** The old Bluegiga BLE112 module negotiates only the minimum ATT MTU (the BGM220S: 247). */
const val carefulMTU = 23

/** The Bluetooth module of a connection. */
enum class BluetoothModule(val text: String) {
    /** BGM220S of the new meter revision. */
    NEW("BGM220S (new revision)"),

    /** BLE112 of the old revision with its original firmware: careful mode, link 2. */
    OLD("BLE112 (old revision)"),

    /** BLE112 of the old revision with our own firmware: fast, never careful mode or link 2. */
    OWN("BLE112 (old revision) with our module firmware");

    /** The module with our firmware's version, as shown: "…, M-1.00"; "…, before M-1.00" for format 1. */
    fun text(version: String?): String = when {
        this != OWN || version == null -> text
        version.isEmpty() -> "$text, before M-1.00"
        else -> "$text, $version"
    }

    companion object {
        /** Only our own firmware of the BLE112 has this service. */
        const val ownService = "a1210001-5f2e-4b0a-9d61-7c3a86e2f410"

        /** Its state: format, causes, counters, from format 2 the version (ble-module src/att.c load_state). */
        const val ownState = "a1210002-5f2e-4b0a-9d61-7c3a86e2f410"

        /** The version "M-x.yz" at the end of our module's state (format 2), "" for a module firmware from before the
         *  version numbers (format 1), null when the state cannot be read (as the companion's link.module_version). */
        fun moduleVersion(state: ByteArray): String? {
            if (state.isEmpty()) return null
            val format = state[0].toInt() and 0xFF
            if (format == 1) return ""
            if (format != 2 || state.size < 8) return null
            val at = 8 + 2 * (state[7].toInt() and 0xFF)
            if (state.size < at + 6) return null
            val text = String(state, at, 6, Charsets.US_ASCII)
            return if (text.startsWith("M-")) text else null
        }

        /** Bytes of an answer that are here when the next card piece is asked for with our module (Card.chunksAhead): an
         *  MTU over 23 is offered by our module only at 115200 and only with the hold of a request until the meter is
         *  quiet (ble-module src/att.c, src/uart.c), so the next piece goes at the first bytes; else Card.AHEAD_BYTES. */
        fun aheadBytes(mtu: Int?): Int = if ((mtu ?: 0) > carefulMTU) Card.AHEAD_HELD else Card.AHEAD_BYTES

        /** null: the Bluetooth stack gave no MTU. */
        fun of(mtu: Int?, own: Boolean): BluetoothModule? = when {
            own -> OWN
            mtu == null -> null
            mtu == carefulMTU -> OLD
            else -> NEW
        }
    }
}

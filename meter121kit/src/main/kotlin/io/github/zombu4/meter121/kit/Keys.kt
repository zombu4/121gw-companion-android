// Remote keys: the meter's eight keys as key frames F4.  Port of Keys.swift of the iPhone app's Meter121Kit.
// (firmware ble/commands.s fn_0800C332, key/keys.s fn_08014AE6; companion keys.py).  Short press 1..8, long press the same
// with bit 7 set.  A remote SETUP is refused by the meter while logging and starts an offset calibration in calibration
// mode, so the app asks for a deliberate confirmation.

package io.github.zombu4.meter121.kit

import java.util.Locale

enum class MeterKey(val rawValue: String) {
    RANGE("RANGE"), HOLD("HOLD"), REL("REL"), PEAK("PEAK"), MODE("MODE"), MINMAX("MINMAX"), MEM("MEM"), SETUP("SETUP");

    val shortCode: Int
        get() = when (this) {
            RANGE -> 1
            HOLD -> 2
            REL -> 3
            PEAK -> 4
            MODE -> 5
            MINMAX -> 6
            MEM -> 7
            SETUP -> 8
        }

    val label: String get() = if (this == MINMAX) "MIN/MAX" else rawValue

    fun code(long: Boolean = false): Int = shortCode or (if (long) 0x80 else 0)

    fun frame(long: Boolean = false): ByteArray = Frames.keyFrame(code(long))

    companion object {
        /** A key from its name in any case; MIN/MAX, MIN_MAX and MIN-MAX also. */
        fun fromName(name: String): MeterKey? {
            // Foundation's .whitespaces: the tab and the Unicode space separators (not line ends)
            var k = name.trim { it == '\t' || Character.getType(it) == Character.SPACE_SEPARATOR.toInt() }.uppercase(Locale.ROOT)
            if (k == "MIN/MAX" || k == "MIN_MAX" || k == "MIN-MAX") k = "MINMAX"
            return entries.firstOrNull { it.rawValue == k }
        }
    }
}

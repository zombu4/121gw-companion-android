// Decode the 121GW status frame into the reading as the meter's display shows it.  Port of Display.swift of the iPhone
// app's Meter121Kit (companion display.py).
//
// The decimal point of the main value is not in the frame: the meter takes it from dec_table[mode][range]
// (mode/mode.s:968-994), and the unit prefix from the annunciator routines (lcd/annun.s).  Both are tables here, taken
// from the firmware sources, not from the official app.  What the frame cannot tell is not shown rather than guessed.

package io.github.zombu4.meter121.kit

import java.time.Instant

data class Bargraph(
    val shown: Boolean,
    val lit: Int,            // segments lit including segment 0
    val negative: Boolean,
    val label: String,       // full-scale label "5", "50", "500", "1000"
)

data class Reading(
    val t: Instant,
    val mode: Int,
    val modeName: String,
    val range: Int,
    val text: String,        // the main display as shown ("-----" when the mode/range is not one the meter has)
    val value: Double?,      // in the displayed unit; null on overload or blank
    val unit: String,
    val dp: Int?,
    val overload: Boolean,
    val subLabel: String,
    val subText: String,
    val subUnit: String,
    val symbols: List<String>,
    val bar: Bargraph,
    val raw: ByteArray,
    val clamp: Int = 0,      // the clamp ratio code 1..4 of a reading shown in amperes, else 0
) {
    /** mode / unit / range / clamp code: the key the statistics and the trend restart on (another ratio restarts too). */
    val scaleKey: String get() = "$mode/$unit/$range/$clamp"

    override fun equals(other: Any?): Boolean =
        other is Reading && t == other.t && mode == other.mode && modeName == other.modeName && range == other.range &&
            text == other.text && value == other.value && unit == other.unit && dp == other.dp &&
            overload == other.overload && subLabel == other.subLabel && subText == other.subText &&
            subUnit == other.subUnit && symbols == other.symbols && bar == other.bar && raw.contentEquals(other.raw) &&
            clamp == other.clamp

    override fun hashCode(): Int = (t.hashCode() * 31 + mode) * 31 + raw.contentHashCode()
}

object Display {
    val modes = listOf(
        "LowZ", "DCV", "ACV", "DCmV", "ACmV", "TEMP", "FREQ", "PULSE", "DUTY", "OHM", "BEEP",
        "DIODE", "CAP", "uVA", "mVA", "VA", "ACuA", "DCuA", "ACmA", "DCmA", "ACA", "DCA",
        "DCuVA", "DCmVA", "DCVA",
    )

    // (digits after the point, unit as lit on the glass) per reachable range (dec_table, lcd/annun.s)
    private val table: Map<Int, List<Pair<Int, String?>>> = mapOf(
        0 to listOf(1 to "V"),
        1 to listOf(4 to "V", 3 to "V", 2 to "V", 1 to "V"),
        2 to listOf(4 to "V", 3 to "V", 2 to "V", 1 to "V"),
        3 to listOf(3 to "mV", 2 to "mV"),
        4 to listOf(3 to "mV", 2 to "mV"),
        5 to listOf(1 to null),                                                  // unit from [6]
        6 to listOf(3 to "Hz", 2 to "Hz", 4 to "kHz", 3 to "kHz", 2 to "kHz"),
        7 to listOf(4 to "ms", 3 to "ms", 2 to "ms"),
        8 to listOf(1 to "%"),
        9 to listOf(3 to "Ω", 2 to "Ω", 4 to "kΩ", 3 to "kΩ", 2 to "kΩ", 4 to "MΩ", 3 to "MΩ"),
        10 to listOf(2 to "Ω"),
        11 to listOf(4 to "V", 3 to "V"),
        12 to listOf(3 to "nF", 2 to "nF", 4 to "µF", 3 to "µF", 2 to "µF", 0 to "µF"),
        13 to listOf(2 to "µVA", 1 to "µVA", 1 to "µVA", 0 to "µVA"),
        14 to listOf(3 to "mVA", 2 to "mVA", 2 to "mVA", 1 to "mVA"),
        15 to listOf(1 to "mVA", 0 to "mVA", 3 to "VA", 2 to "VA"),
        16 to listOf(3 to "µA", 2 to "µA"),
        17 to listOf(3 to "µA", 2 to "µA"),
        18 to listOf(4 to "mA", 3 to "mA"),
        19 to listOf(4 to "mA", 3 to "mA"),
        20 to listOf(2 to "mA", 4 to "A", 3 to "A"),
        21 to listOf(2 to "mA", 4 to "A", 3 to "A"),
        22 to listOf(2 to "µVA", 1 to "µVA", 1 to "µVA", 0 to "µVA"),
        23 to listOf(3 to "mVA", 2 to "mVA", 2 to "mVA", 1 to "mVA"),
        24 to listOf(1 to "mVA", 0 to "mVA", 3 to "VA", 2 to "VA"),
    )

    /** Continuity threshold texts (BEEP, sub codes 0xAA + 0..17; set/setup.s set_cont_text). */
    val beepText = listOf(
        "DN 30", "UP 30", "DN300", "UP300", "DN  1", "DN  5", "DN 10", "DN 50",
        "DN100", "DN200", "UP  1", "UP  5", "UP 10", "UP 50", "UP100", "UP200", "DNUSr", "UPUSr",
    )

    internal fun pow10(n: Int): Double = (0 until n).fold(1.0) { a, _ -> a * 10 }

    /** `mag` as digits with `dp` places after the point ("0.0123"). */
    internal fun fixed(mag: Int, dp: Int): String {
        if (dp == 0) return mag.toString()
        val p = pow10(dp).toLong()
        val whole = mag.toLong() / p
        val frac = mag.toLong() % p
        return "$whole." + "0".repeat(dp - frac.toString().length) + frac
    }

    /** What the main display shows: (text, value, unit, digits after the point); text null for a mode/range the meter has not. */
    private class Main(val text: String?, val value: Double?, val unit: String, val dp: Int?)

    private fun main(f: ByteArray, mode: Int, rng: Int): Main {
        var mag = (((f[5].u8 shr 6) and 3) shl 16) or (f[7].u8 shl 8) or f[8].u8
        val neg = (f[6].u8 and 0x40) != 0
        val rows = table[mode]
        if (rows == null || rng >= rows.size) return Main(null, null, "", null)
        var dp = rows[rng].first
        var unit = rows[rng].second ?: ""
        if (mode == 5) unit = if ((f[6].u8 and 0x20) != 0) "°C" else if ((f[6].u8 and 0x10) != 0) "°F" else ""
        val ovl = (f[6].u8 and 0x80) != 0                          // overload: value bytes are stale
        if (mag > 99999 && !ovl) {                                 // only through REL: trunc(D/10), dp - 1; first, as
            mag /= 10                                              // the clamp view moves this point (ui_clamp_dpos)
            dp = maxOf(dp - 1, 0)
        }
        val code = clampCode(f, mode)
        var fits = true
        if (code != 0) {
            val (shown, u) = clampPoint(dp, mode, code)
            unit = u
            if (shown != null) dp = shown else fits = false
        }
        if (ovl) return Main("OFL", null, unit, dp)
        if (!fits) return Main("OFL", null, unit, null)            // clamp: the current does not fit the five digits
        var text = fixed(mag, dp)
        var value = mag.toDouble() / pow10(dp)
        if (neg) {
            text = "-$text"
            value = -value
        }
        return Main(text, value, unit, dp)
    }

    /** The sub display: (label, text, unit). */
    private fun sub(f: ByteArray, mode: Int): Triple<String, String, String> {
        val code = f[9].u8
        val fl = f[10].u8
        val v = (f[11].u8 shl 8) or f[12].u8
        val d = fl and 0x0F
        val sign = if ((fl and 0x40) != 0) "-" else ""
        fun num(value: Int, dp: Int): String = sign + fixed(value, dp)
        if (mode == 10 && code >= 0xAA && code < 0xAA + beepText.size) {
            var text = beepText[code - 0xAA]
            if (code >= 0xAA + 16) text = text.take(2) + " $v"
            return Triple("threshold", text, if (code >= 0xAA + 16) "Ω" else "")
        }
        return when (code) {
            100, 105 -> {
                if ((fl and 0x80) != 0) Triple("temp", "OPEN", "")
                else Triple("temp", num(v, 1), if (code == 100) "°C" else "°F")
            }
            110 -> Triple("battery", fixed(v, 1), "V")
            120, 125 -> Triple("auto off", if (code == 120) "on" else "off", "")
            130 -> Triple("year", (2000 + f[12].u8).toString(), "")
            135 -> Triple("date", fmt("%02d-%02d", f[11].u8, f[12].u8), "")
            140 -> Triple("time", fmt("%02d:%02d", f[11].u8, f[12].u8), "")
            160 -> Triple("contrast", f[12].u8.toString(), "")
            6 -> {
                if ((fl and 0x80) != 0) Triple("freq", "OFL", "")
                else Triple("freq", num(v, d), if ((fl and 0x20) != 0) "kHz" else "Hz")
            }
            180 -> {
                if ((fl and 0x80) != 0) Triple("dB", "OFL", "")
                else Triple("dB", num(v, d), "dB")
            }
            150 -> Triple("burden", num(v, d), if (mode in 16..21) "mV" else "")
            0x9B, 0x9C -> Triple("burden", if (code == 0x9B) "on" else "off", "")
            1, 2 -> {
                if ((fl and 0x80) != 0) Triple("voltage", "OFL", "")
                else Triple("voltage", num(v, d), "V")
            }
            in 0x10..0x15 -> {
                if ((fl and 0x80) != 0) Triple("current", "OFL", "")
                else Triple("current", num(v, d), if ((mode == 15 || mode == 24) && d == 3) "A" else "mA")
            }
            11 -> Triple("source", v.toString(), "V")
            else -> Triple("", "", "")
        }
    }

    private fun symbols(f: ByteArray): List<String> {
        val s15 = f[15].u8
        val s16 = f[16].u8
        val s17 = f[17].u8
        val out = mutableListOf<String>()
        if ((s15 and 0x10) != 0) out.add("AC")
        if ((s15 and 0x08) != 0) out.add("DC")
        if ((s15 and 0x04) != 0) out.add("AUTO")
        if ((s15 and 0x02) != 0) out.add("APO")
        if ((s15 and 0x01) != 0) out.add("BAT")
        if ((s15 and 0x40) != 0) out.add("1kHz")
        val peak = (s15 and 0x20) != 0
        if (peak) out.add("PEAK")
        if ((s16 and 0x40) != 0) out.add("BT")
        if ((s16 and 0x20) != 0) out.add("HV")
        if ((s16 and 0x10) != 0) out.add("REL")
        val mm = s16 and 0x07
        if (peak) {
            out += mapOf(1 to listOf("MAX"), 2 to listOf("MIN"))[mm] ?: emptyList()
        } else {
            out += mapOf(1 to listOf("MAX"), 2 to listOf("MIN"), 3 to listOf("AVG"), 4 to listOf("MIN", "MAX", "AVG"))[mm]
                ?: emptyList()
        }
        when ((s17 shr 2) and 3) {
            1 -> out.add("A-HOLD")
            2 -> out.add("HOLD")
            else -> {}
        }
        if ((s17 and 0x10) != 0) out.add("MEM")
        return out
    }

    private fun bar(f: ByteArray): Bargraph {
        if ((f[13].u8 and 0x10) != 0) return Bargraph(shown = false, lit = 0, negative = false, label = "")
        return Bargraph(
            shown = true, lit = minOf(f[14].u8, 25) + 1, negative = (f[13].u8 and 0x04) != 0,
            label = listOf("5", "50", "500", "1000")[f[13].u8 and 0x03],
        )
    }

    // Current clamp (firmware F-1.35, GitHub issue 39; SETUP page CLP): in DCV, ACV, DCmV and ACmV the meter shows the
    // clamp's voltage as current.  The frame keeps the volt counts, mode and range; byte [13] bits 7..5 carry the ratio
    // code: 1 = 1 mV/A, 2 = 10 mV/A, 3 = 100 mV/A, 4 = 1 V/A (0 off).  The point moves by clampShift[code] places (three
    // fewer in the mV modes); more than 4 places -> mA, fewer than none -> the meter shows its overload text OFL.
    private val clampShift = mapOf(1 to 3, 2 to 2, 3 to 1, 4 to 0)

    /** The clamp ratio code of the frame (1...4), or 0 when the meter shows volts. */
    fun clampCode(f: ByteArray, mode: Int): Int {
        val code = (f[13].u8 shr 5) and 7
        return if (mode in 1..4 && clampShift[code] != null) code else 0
    }

    /** (digits after the point, unit) of a clamp reading; null digits when it does not fit the display (OFL). */
    private fun clampPoint(dp: Int, mode: Int, code: Int): Pair<Int?, String> {
        val shown = dp - (clampShift.getValue(code) - (if (mode == 3 || mode == 4) 3 else 0))
        if (shown < 0) return Pair(null, "A")
        if (shown > 4) return Pair(shown - 3, "mA")
        return Pair(shown, "A")
    }

    /** Reading of a checked 19-byte status frame received at time t. */
    fun decode(f: ByteArray, at: Instant = Instant.now()): Reading {
        val mode = f[5].u8 and 0x3F
        val rng = f[6].u8 and 0x0F
        val m = main(f, mode, rng)
        val (label, subText, subUnit) = sub(f, mode)
        return Reading(
            t = at, mode = mode, modeName = if (mode < modes.size) modes[mode] else "mode $mode", range = rng,
            text = m.text ?: "-----", value = m.value, unit = m.unit, dp = m.dp, overload = m.text == "OFL",
            subLabel = label, subText = subText, subUnit = subUnit, symbols = symbols(f), bar = bar(f), raw = f,
            clamp = clampCode(f, mode),
        )
    }
}

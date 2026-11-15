// Readings of a session: statistics, trend history and the CSV rows of a recording.  Port of Session.swift of the iPhone
// app's Meter121Kit (companion record.py).
//
// Only readings with a numeric value enter the statistics and the trend (an overload or a blank is a gap in the
// trace); every reading goes into the recording.  The statistics restart when the mode, the unit or the range changes.

package io.github.zombu4.meter121.kit

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class RunningStats {
    var key: String? = null
        private set
    var n = 0
        private set
    var min: Double? = null
        private set
    var max: Double? = null
        private set
    private var meanValue = 0.0
    private var m2 = 0.0

    fun reset(key: String?) {
        n = 0
        min = null
        max = null
        meanValue = 0.0
        m2 = 0.0
        this.key = key
    }

    fun add(key: String, v: Double) {
        if (key != this.key) reset(key)
        n += 1
        min = Math.min(min ?: v, v)
        max = Math.max(max ?: v, v)
        val d = v - meanValue                               // Welford
        meanValue += d / n.toDouble()
        m2 += d * (v - meanValue)
    }

    val mean: Double? get() = if (n > 0) meanValue else null
    val sd: Double? get() = if (n > 1) Math.sqrt(m2 / (n - 1).toDouble()) else null

    override fun equals(other: Any?): Boolean =
        other is RunningStats && key == other.key && n == other.n && min == other.min && max == other.max &&
            meanValue == other.meanValue && m2 == other.m2

    override fun hashCode(): Int = (key?.hashCode() ?: 0) * 31 + n
}

data class TrendPoint(val t: Instant, val value: Double?, val key: String)

enum class CSVFormat(val separator: String, val decimal: String) {
    COMMA(",", "."), SEMICOLON(";", ",");                   // ", and ." or "; and ," (countries with a decimal comma)
}

class Session {
    companion object {
        const val trendPoints = 6000                        // 10 minutes at 10 readings a second, 5 at 20

        val csvHeader = listOf("time", "mode", "display", "unit", "value", "sub display", "sub unit", "symbols")

        /** The header of a recording with voice notes: the columns of csvHeader and "note". */
        val csvHeaderNotes = csvHeader + listOf("note")

        internal fun csvField(s: String, sep: String): String {
            if (s.contains(sep) || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
                return "\"" + s.replace("\"", "\"\"") + "\""
            }
            return s
        }

        /** Python repr() of a float, as the companion writes the value column ("1.2345", "-0.5", "12.0"). */
        internal fun pyRepr(v: Double): String {
            if (v == Math.rint(v) && Math.abs(v) < 1e16) return formatFixed(v, 1)
            // the shortest digits that read back as v (Double.toString since JDK 19), placed as Swift's description does
            val neg = v < 0
            val bd = BigDecimal(java.lang.Double.toString(Math.abs(v))).stripTrailingZeros()
            val digits = bd.unscaledValue().toString()
            val exp = digits.length - 1 - bd.scale()           // decimal exponent of the first digit
            val sign = if (neg) "-" else ""
            if (exp < -4 || exp >= 16) {
                val mant = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
                return sign + mant + "e" + (if (exp < 0) "-" else "+") + fmt("%02d", Math.abs(exp))
            }
            return sign + bd.toPlainString()
        }

        fun csvLine(fields: List<String>, format: CSVFormat): String =
            fields.joinToString(format.separator) { csvField(it, format.separator) } + "\r\n"

        fun csvRow(r: Reading, format: CSVFormat, timeZone: ZoneId = ZoneId.systemDefault()): String =
            csvLine(csvFields(r, format, timeZone), format)

        /** A row of a recording with voice notes: the reading and its note, or (reading null) the time and the note alone. */
        fun csvRow(row: NoteRow, format: CSVFormat, timeZone: ZoneId = ZoneId.systemDefault()): String {
            val reading = row.reading
            val fields = if (reading != null) {
                csvFields(reading, format, timeZone)
            } else {
                listOf(csvTime(row.time, format, timeZone)) + List(csvHeader.size - 1) { "" }
            }
            return csvLine(fields + listOf(row.note), format)
        }

        internal fun csvTime(t: Instant, format: CSVFormat, timeZone: ZoneId): String {
            val f = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(timeZone)
            val ms = ((t.timeIntervalSince1970 % 1.0) * 1000).toInt()
            return f.format(t) + format.decimal + fmt("%03d", ms)
        }

        internal fun csvFields(r: Reading, format: CSVFormat, timeZone: ZoneId): List<String> {
            val d = format.decimal
            fun num(s: String): String = if (d == ".") s else s.replace(".", d)
            return listOf(
                csvTime(r.t, format, timeZone), r.modeName, num(r.text), r.unit,
                r.value?.let { num(pyRepr(it)) } ?: "", num(r.subText), r.subUnit, r.symbols.joinToString(" "),
            )
        }

        fun recordingName(start: Instant, timeZone: ZoneId = ZoneId.systemDefault()): String {
            val f = DateTimeFormatter.ofPattern("'121GW_'yyyy-MM-dd'_'HH-mm-ss'.csv'", Locale.ROOT).withZone(timeZone)
            return f.format(start)
        }
    }

    val stats = RunningStats()
    private val trendValue = ArrayList<TrendPoint>()
    val trend: List<TrendPoint> get() = trendValue
    var last: Reading? = null
        private set
    var statsDP: Int? = null
        private set
    var frames = 0
        private set

    fun add(r: Reading) {
        frames += 1
        last = r
        val v = r.value
        if (v != null) {
            stats.add(r.scaleKey, v)
            statsDP = r.dp
        }
        trendValue.add(TrendPoint(r.t, r.value, r.scaleKey))
        if (trendValue.size > trendPoints + 500) trendValue.subList(0, trendValue.size - trendPoints).clear()
    }

    fun resetStats() {
        stats.reset(stats.key)
    }

    /** The trend in the scale of the statistics (points of another mode/unit/range are gaps). */
    fun trendInScale(): List<TrendPoint> =
        trendValue.takeLast(trendPoints).map { p ->
            TrendPoint(p.t, if (p.key == stats.key) p.value else null, p.key)
        }
}

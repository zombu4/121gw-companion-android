// Which readings go into the CSV rows of a recording (GitHub issue 40 of the iPhone app).  Port of LogTrigger.swift of
// the iPhone app's Meter121Kit.  The meter's own logging
// trigger (settings tr, In, Ch; USER_GUIDE "Logging trigger") drives the log on the SD card; this applies the same rules
// on the phone to the readings it receives, and adds one that only the phone has: a row when a sentence is spoken.
//
//   every reading   a row for every reading (the behaviour before the trigger existed)
//   interval        a row every `interval` seconds (0: every reading)
//   on change       a row when the displayed digits changed by at least `threshold` counts since the last row, checked once
//                   a second; a change of mode, unit, range or clamp ratio, or between a number and OFL / blank counts as
//                   a change; with an interval above 0 also a row every interval
//   on limit        a row when the limit verdict (PASS / HI / LO, Derived.kt) changes; with an interval above 0 also a
//                   row every interval while the reading is outside the limits (HI or LO) or no limit is set (as the
//                   meter's tr-Lt without a test, firmware log/trigger.s log_trig_interval)
//   on voice        a row only where a sentence is placed (Notes.kt): all readings go to the NotePlacer, and the rows it
//                   hands out without a note are dropped (keepsVoiceRow); needs voice notes
// The first reading of a recording is always written (not in voice mode).  Only the CSV rows follow the trigger; the live
// display, the statistics and the trend get every reading.

package io.github.zombu4.meter121.kit

import java.time.Instant

enum class LogTriggerMode(val rawValue: String) {
    EVERY("every"), INTERVAL("interval"), CHANGE("change"), LIMIT("limit"), VOICE("voice");

    val label: String
        get() = when (this) {
            EVERY -> "every reading"
            INTERVAL -> "interval"
            CHANGE -> "on change"
            LIMIT -> "on limit verdict"
            VOICE -> "on voice"
        }
}

class LogTrigger(
    val mode: LogTriggerMode = LogTriggerMode.EVERY,
    interval: Int = defaultInterval,
    threshold: Int = defaultThreshold,
) {
    companion object {
        val intervalRange = 0..999                           // seconds, as the meter's In
        val thresholdRange = 1..255                          // counts, as the meter's Ch
        const val defaultInterval = 1                        // when the meter's values are not known
        const val defaultThreshold = 10
        const val checkPeriod: Double = 1.0                  // the meter looks for a change once a second

        /** The displayed digits as an integer, sign included (1.2345 V with 4 places: 12345); null on OFL or blank. */
        fun counts(r: Reading): Int? {
            val v = r.value ?: return null
            val x = v * Math.pow(10.0, (r.dp ?: 0).toDouble())
            // Double.rounded(): to the nearest, halves away from zero
            val a = Math.abs(x)
            val whole = Math.floor(a)
            val rounded = if (a - whole >= 0.5) whole + 1 else whole
            return (if (x < 0) -rounded else rounded).toInt()
        }

        /** Whether `r` differs from the reading of the last row by `threshold` counts, or by kind. */
        internal fun changed(last: Reading, r: Reading, threshold: Int): Boolean {
            if (last.scaleKey != r.scaleKey) return true
            val a = counts(last)
            val b = counts(r)
            return if (a == null && b == null) false else if (a != null && b != null) Math.abs(a - b) >= threshold else true
        }

        /**
         * Voice mode: a row that came out of the NotePlacer is written when it carries a note (a reading without a note is
         * dropped; a note alone, from a late phrase, is kept).
         */
        fun keepsVoiceRow(row: NoteRow): Boolean = row.note.isNotEmpty()
    }

    val interval: Int = interval.coerceIn(intervalRange.first, intervalRange.last)
    val threshold: Int = threshold.coerceIn(thresholdRange.first, thresholdRange.last)
    private var lastRow: Instant? = null                     // time and reading of the last row written
    private var lastReading: Reading? = null
    private var lastCheck: Instant? = null                   // the last once-a-second change check
    private var lastVerdict: String? = null                  // verdict of the reading before

    /** The next reading, in time order, with its limit verdict (null without a limit); true when it gets a row. */
    fun accept(r: Reading, verdict: String? = null): Boolean {
        if (mode == LogTriggerMode.EVERY || mode == LogTriggerMode.VOICE) return true
        val before = lastVerdict
        lastVerdict = verdict
        val at = lastRow
        val last = lastReading
        if (at == null || last == null) {                    // the first reading of the recording
            lastCheck = r.t
            return write(r)
        }
        val due = interval > 0 && r.t.timeIntervalSince(at) >= interval.toDouble()
        return when (mode) {
            LogTriggerMode.INTERVAL -> if (interval == 0 || due) write(r) else false
            LogTriggerMode.CHANGE -> {
                var hit = due
                if (r.t.timeIntervalSince(lastCheck ?: r.t) >= checkPeriod) {
                    lastCheck = r.t
                    if (changed(last, r, threshold)) hit = true
                }
                if (hit) write(r) else false
            }
            LogTriggerMode.LIMIT -> {
                val outside = verdict != "PASS"              // HI, LO, or no limit set (null): interval rows
                if (verdict != before || (due && outside)) write(r) else false
            }
            LogTriggerMode.EVERY, LogTriggerMode.VOICE -> true
        }
    }

    private fun write(r: Reading): Boolean {
        lastRow = r.t
        lastReading = r
        return true
    }
}

// Port of LogTriggerTests.swift: the logging trigger of a recording (LogTrigger.kt, issue 40): the meter's rules for
// interval, on change and on limit verdict applied to the readings, and voice mode, which keeps only the rows that
// carry a note.
package io.github.zombu4.meter121.kit

import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogTriggerTests {
    private val t0: Instant = instantOfEpochSeconds(1_762_900_000.0)

    /** A DCV reading (4 places) of `value` counts at t0 + s; `range` 0..3 changes the scale, `ofl` is an overload. */
    private fun reading(s: Double, value: Int = 10000, range: Int = 0, ofl: Boolean = false): Reading {
        val f = ByteArray(19)
        f[0] = 0xF2.toByte(); f[5] = 1; f[6] = (range or (if (ofl) 0x80 else 0)).toByte()
        f[7] = ((value shr 8) and 0xFF).toByte(); f[8] = (value and 0xFF).toByte(); f[13] = 0x10
        f[18] = Frames.xor(f, 0, 18).toByte()
        return Display.decode(f, at = t0.addingTimeInterval(s))
    }

    /** Readings every 0.5 s from 0 to `until`; the times (s) of the ones that got a row. */
    private fun rows(
        trigger: LogTrigger, until: Double, value: (Double) -> Int = { 10000 }, verdict: (Double) -> String? = { null },
    ): List<Double> {
        val out = ArrayList<Double>()
        var s = 0.0
        while (s <= until) {
            if (trigger.accept(reading(s, value(s)), verdict = verdict(s))) out.add(s)
            s += 0.5
        }
        return out
    }

    @Test
    fun testEveryReadingKeepsAll() {
        assertEquals(5, rows(LogTrigger(mode = LogTriggerMode.EVERY), until = 2.0).size)
    }

    @Test
    fun testIntervalRowsAndZeroIsEveryReading() {
        assertEquals(listOf(0.0, 2.0, 4.0, 6.0), rows(LogTrigger(mode = LogTriggerMode.INTERVAL, interval = 2), until = 6.0))
        assertEquals(5, rows(LogTrigger(mode = LogTriggerMode.INTERVAL, interval = 0), until = 2.0).size)
        assertEquals(listOf(0.0), rows(LogTrigger(mode = LogTriggerMode.INTERVAL, interval = 1000), until = 2.0))      // clamped to 999
    }

    @Test
    fun testCountsAreTheDisplayedDigits() {
        assertEquals(12345, LogTrigger.counts(reading(0.0, 12345)))
        assertNull(LogTrigger.counts(reading(0.0, ofl = true)))
        val base = reading(0.0, 500)
        val neg = base.copy(value = -base.value!!)
        assertEquals(-500, LogTrigger.counts(neg))
    }

    @Test
    fun testChangeIsCheckedOnceASecond() {
        // +50 counts at 0.5 s and back at 1.0 s: the check at 1.0 s sees 2 counts; 20 counts at 2.0 s is a row
        val v: (Double) -> Int = { s -> if (s == 0.5) 10050 else if (s == 1.0) 10002 else if (s >= 2.0) 10020 else 10000 }
        assertEquals(listOf(0.0, 2.0), rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 10), until = 3.0, value = v))
        // the threshold itself counts (10 counts is a change, 9 is not)
        assertEquals(
            listOf(0.0, 1.0),
            rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 10), until = 2.0, value = { if (it >= 1) 10010 else 10000 }),
        )
        assertEquals(
            listOf(0.0),
            rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 10), until = 2.0, value = { if (it >= 1) 10009 else 10000 }),
        )
    }

    @Test
    fun testChangeIsAgainstTheLastRowNotTheLastReading() {
        // 4 counts a second: 4, 8 stay below 10, the third second (12 counts from the row) writes
        assertEquals(
            listOf(0.0, 3.0),
            rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 10), until = 4.0, value = { 10000 + it.toInt() * 4 }),
        )
    }

    @Test
    fun testChangeWithAnIntervalAlsoWritesEveryInterval() {
        assertEquals(listOf(0.0, 3.0, 6.0), rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 3, threshold = 10), until = 6.0))
        assertEquals(listOf(0.0), rows(LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 10), until = 6.0))
    }

    @Test
    fun testScaleChangeIsAChange() {
        val t = LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 200)
        assertTrue(t.accept(reading(0.0, 1000)))
        assertFalse(t.accept(reading(0.5, 1000)))
        assertFalse(t.accept(reading(1.0, 1001)))                          // 1 count
        assertTrue(t.accept(reading(2.0, 1001, range = 1)))                 // same digits, another range
    }

    @Test
    fun testOverloadAndBlankAreChanges() {
        val t = LogTrigger(mode = LogTriggerMode.CHANGE, interval = 0, threshold = 200)
        assertTrue(t.accept(reading(0.0, 1000)))
        assertTrue(t.accept(reading(1.0, ofl = true)))                      // number -> OFL
        assertFalse(t.accept(reading(2.0, ofl = true)))                     // OFL -> OFL
        assertTrue(t.accept(reading(3.0, 1000)))                           // OFL -> number
    }

    @Test
    fun testLimitVerdictChangesAndIntervalWhileOutside() {
        val verdict: (Double) -> String? = { s -> if (s < 1) "PASS" else if (s < 3.5) "HI" else "PASS" }
        assertEquals(listOf(0.0, 1.0, 3.5), rows(LogTrigger(mode = LogTriggerMode.LIMIT, interval = 0), until = 6.0, verdict = verdict))
        // every 2 s while HI (row at 1.0, again at 3.0), none while PASS
        assertEquals(listOf(0.0, 1.0, 3.0, 3.5), rows(LogTrigger(mode = LogTriggerMode.LIMIT, interval = 2), until = 6.0, verdict = verdict))
    }

    @Test
    fun testNoLimitMeansTheFirstReadingAndTheInterval() {                   // as the meter's tr-Lt without a test
        assertEquals(listOf(0.0), rows(LogTrigger(mode = LogTriggerMode.LIMIT, interval = 0), until = 5.0))
        assertEquals(listOf(0.0, 2.0, 4.0), rows(LogTrigger(mode = LogTriggerMode.LIMIT, interval = 2), until = 5.0))
    }

    @Test
    fun testVoiceKeepsOnlyRowsWithANote() {
        val t = LogTrigger(mode = LogTriggerMode.VOICE)
        assertTrue(t.accept(reading(0.0)))                                   // every reading goes to the placer
        val p = NotePlacer(hold = 8.0)                                       // "too late" comes after its rows
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= 20) {
            out += p.add(reading(s))
            if (s == 5.0) out += p.add(NotePhrase(t0.addingTimeInterval(3.2), "probe on TP3"))
            if (s == 20.0) out += p.add(NotePhrase(t0.addingTimeInterval(1.0), "too late"))    // its rows are out
            s += 0.5
        }
        out += p.finish()
        val kept = out.filter { LogTrigger.keepsVoiceRow(it) }
        assertEquals(42, out.size)                                           // 41 readings and the late phrase's row
        assertEquals(listOf("probe on TP3", "too late"), kept.map { it.note })
        assertEquals(t0.addingTimeInterval(3.0), kept[0].reading?.t)         // the row of the reading nearest to 3.2 s
        assertNull(kept[1].reading)                                          // 19 s late, its reading out of memory: time and note
    }

    @Test
    fun testTheWideSettingsAnswerCarriesTheLoggingInterval() {
        runBlocking {
            val m = FakeMeter()
            m.raw[0x018] = 600
            val r = SettingsClient(m.client).read()
            assertEquals(600, r.interval)
            assertEquals(10, r.items.firstOrNull { it.code == "Ch" }?.value)
            assertFalse(r.items.any { it.id == 0x018 })                      // no row for it
            val m1 = FakeMeter()                                             // a one-byte answer holds no 0..999 interval
            m1.raw[0x018] = 200
            val old = SettingsClient(m1.client, userCont = false).read()
            assertNull(old.interval)
        }
    }
}

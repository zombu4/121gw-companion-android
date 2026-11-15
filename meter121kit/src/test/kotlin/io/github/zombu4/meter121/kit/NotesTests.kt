// Port of NotesTests.swift: voice notes (Notes.kt): a phrase lands in the reading row nearest to where it began; rows
// wait `hold` seconds for their phrases; a late phrase, or one with no reading near it, gets a row of its own; the CSV
// gets a note column.
package io.github.zombu4.meter121.kit

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotesTests {
    private val t0: Instant = instantOfEpochSeconds(1_762_900_000.0)
    private val utc: ZoneId = ZoneId.of("UTC")

    /** A DCV reading of 1.2345 V at t0 + s. */
    private fun reading(s: Double): Reading {
        val b = ByteArray(19)
        b[0] = 0xF2.toByte(); b[5] = 1; b[7] = 0x30; b[8] = 0x39; b[13] = 0x10
        b[18] = Frames.xor(b, 0, 18).toByte()
        return Display.decode(b, at = t0.addingTimeInterval(s))
    }

    private fun phrase(s: Double, text: String): NotePhrase = NotePhrase(t0.addingTimeInterval(s), text)

    /** Readings every 0.5 s from 0 to `until`, the phrases given after their reading at `after`; all rows out. */
    private fun run(until: Double, phrases: List<Pair<Double, NotePhrase>>, hold: Double = 8.0): List<NoteRow> {
        val p = NotePlacer(hold = hold)
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= until) {
            out += p.add(reading(s))
            for ((after, ph) in phrases) if (after == s) out += p.add(ph)
            s += 0.5
        }
        return out + p.finish()
    }

    private fun notes(rows: List<NoteRow>): List<Triple<Double, Boolean, String>> =
        rows.filter { it.note.isNotEmpty() }.map { Triple(it.time.timeIntervalSince(t0), it.reading != null, it.note) }

    @Test
    fun testPhraseLandsInTheNearestRow() {
        // spoken at 3.2 s, recognised 2 s later: the row of 3.0 s (nearer than 3.5 s) carries it
        val rows = run(until = 20.0, phrases = listOf(5.0 to phrase(3.2, "probe on TP3")))
        assertEquals(41, rows.size)                                  // every reading once, no extra row
        val n = notes(rows)
        assertEquals(1, n.size)
        assertEquals(3.0, n[0].first, 1e-9)
        assertTrue(n[0].second)
        assertEquals("probe on TP3", n[0].third)
        assertEquals(rows.map { it.time }, rows.map { it.time }.sorted())
    }

    @Test
    fun testRowsAreHeldUntilTheirPhrasesCanArrive() {
        val p = NotePlacer(hold = 8.0)
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= 7.5) {
            out += p.add(reading(s))
            s += 0.5
        }
        assertEquals(0, out.size)                                    // nothing older than 8 s yet
        out += p.add(reading(8.5))
        assertEquals(1, out.size)                                    // the row of 0.0 s
        assertEquals(t0, out[0].time)
    }

    @Test
    fun testTwoPhrasesInOneRowAreJoinedInSpokenOrder() {
        // spoken at 3.9 s and 4.1 s, recognised the other way round, both nearest the row of 4.0 s
        val rows = run(until = 20.0, phrases = listOf(6.0 to phrase(4.1, "said second"), 6.0 to phrase(3.9, "said first")))
        val n = notes(rows)
        assertEquals(1, n.size)
        assertEquals(4.0, n[0].first, 1e-9)
        assertEquals("said first / said second", n[0].third)
    }

    @Test
    fun testPhrasesPlacedTogetherKeepSpokenOrder() {
        // both arrive in the same step and are placed in the same release
        val p = NotePlacer(hold = 8.0)
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= 3.0) {
            out += p.add(reading(s))
            s += 0.5
        }
        out += p.add(phrase(2.1, "B"))
        out += p.add(phrase(1.9, "A"))
        out += p.finish()
        assertEquals(listOf("A / B"), notes(out).map { it.third })
    }

    @Test
    fun testLatePhraseGetsItsOwnRowWithTheReading() {
        // spoken at 1.0 s but recognised only at 15 s (hold 8 s): the row of 1.0 s is written already; the note's own
        // row repeats that reading, so no column is empty (issue 40: an importer merging empty columns moved the note)
        val rows = run(until = 20.0, phrases = listOf(15.0 to phrase(1.0, "late one")))
        assertEquals(42, rows.size)                                  // 41 readings + the note's row
        val n = notes(rows)
        assertEquals(1, n.size)
        assertEquals(1.0, n[0].first, 1e-9)
        assertTrue(n[0].second)
        assertEquals(
            Session.csvLine(Session.csvFields(reading(1.0), CSVFormat.COMMA, ZoneId.systemDefault()) + listOf("late one"), CSVFormat.COMMA),
            Session.csvRow(rows.first { it.note.isNotEmpty() }, CSVFormat.COMMA),
        )
    }

    @Test
    fun testNineSecondsLateStillLandsInItsRowWithTheDefaultHold() {
        // issue 40: recognised 9 s after it began; the default hold of 30 s keeps the row of 1.0 s open
        assertEquals(30.0, NotePlacer().hold)
        val rows = run(until = 40.0, phrases = listOf(10.0 to phrase(1.0, "nine seconds")), hold = NotePlacer().hold)
        assertEquals(81, rows.size)                                  // the readings only
        val n = notes(rows)
        assertEquals(1, n.size)
        assertEquals(1.0, n[0].first, 1e-9)
        assertTrue(n[0].second)
    }

    @Test
    fun testPhraseFarFromEveryReadingGetsItsOwnRow() {
        // readings stop at 5 s (meter off), a phrase at 12 s: no reading within 2 s
        val p = NotePlacer(hold = 8.0)
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= 5.0) {
            out += p.add(reading(s))
            s += 0.5
        }
        out += p.add(phrase(12.0, "meter switched off"))
        out += p.finish()
        val n = notes(out)
        assertEquals(1, n.size)
        assertEquals(12.0, n[0].first, 1e-9)
        assertFalse(n[0].second)
        assertEquals("meter switched off", out.lastOrNull()?.note)            // in time order: after the last reading
    }

    @Test
    fun testEmptyPhrasesAreDropped() {
        val rows = run(until = 10.0, phrases = listOf(4.0 to phrase(2.0, "   "), 4.0 to phrase(2.0, "")))
        assertEquals(21, rows.size)
        assertTrue(notes(rows).isEmpty())
    }

    @Test
    fun testPhrasesBeforeTheFirstReading() {
        val p = NotePlacer(hold = 8.0)
        assertEquals(emptyList(), p.add(phrase(0.2, "start")))
        val out = ArrayList<NoteRow>()
        var s = 0.0
        while (s <= 12.0) {
            out += p.add(reading(s))
            s += 0.5
        }
        out += p.finish()
        val n = notes(out)
        assertEquals(1, n.size)
        assertEquals(0.0, n[0].first, 1e-9)
        assertTrue(n[0].second)
    }

    @Test
    fun testCSVWithNotes() {
        assertEquals(
            "time,mode,display,unit,value,sub display,sub unit,symbols,note\r\n",
            Session.csvLine(Session.csvHeaderNotes, CSVFormat.COMMA),
        )
        val r = reading(0.25)
        assertEquals(
            "2025-11-11 22:26:40.250,DCV,1.2345,V,1.2345,,,,\"TP3, 5 V\"\r\n",
            Session.csvRow(NoteRow(time = r.t, reading = r, note = "TP3, 5 V"), CSVFormat.COMMA, utc),
        )
        assertEquals(
            "2025-11-11 22:26:40,250;DCV;1,2345;V;1,2345;;;;\r\n",
            Session.csvRow(NoteRow(time = r.t, reading = r, note = ""), CSVFormat.SEMICOLON, utc),
        )
        assertEquals(
            "2025-11-11 22:26:41.500,,,,,,,,alone\r\n",
            Session.csvRow(NoteRow(time = t0.addingTimeInterval(1.5), reading = null, note = "alone"), CSVFormat.COMMA, utc),
        )
        assertEquals("2025-11-11 22:26:40.250,DCV,1.2345,V,1.2345,,,\r\n", Session.csvRow(r, CSVFormat.COMMA, utc))
    }
}

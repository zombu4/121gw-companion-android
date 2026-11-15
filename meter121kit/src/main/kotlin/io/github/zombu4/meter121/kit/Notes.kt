// Voice notes in a recording (GitHub issue 1 of the iPhone app): a spoken phrase goes into the "note" column of the
// reading row nearest to the moment the phrase began.  Port of Notes.swift of the iPhone app's Meter121Kit.
// Speech becomes text a few seconds after it is spoken, so the
// rows are held back for `hold` seconds before they are written (30 s: a sentence recognised 9 s late lost its row with
// 8 s, GitHub issue 40); a phrase that arrives later than that gets a row of its own with the reading nearest its start
// repeated, so every column is filled (an importer that merges empty columns moved a note alone into column 2); a phrase
// with no reading within `maxGap` of its start gets a row of its own (time and note only), so nothing is lost.

package io.github.zombu4.meter121.kit

import java.time.Instant

/** One recognised phrase: when it began (wall clock) and its text. */
data class NotePhrase(val start: Instant, val text: String)

/** A row to write: a reading with the notes placed on it, or a note alone (reading null) at `time`. */
data class NoteRow(var time: Instant, var reading: Reading?, var note: String)

class NotePlacer(
    val hold: Double = 30.0,            // seconds a row waits for the phrases spoken at its time
    val maxGap: Double = 2.0,           // a phrase further than this from every held reading gets its own row
) {
    private val held = ArrayList<NoteRow>()                  // rows not written yet, in time order
    private var phrases = ArrayList<NotePhrase>()            // phrases not placed yet
    private var released: Instant? = null                    // time of the last row handed out: a phrase before it is late
    private var written: List<Reading> = emptyList()         // readings handed out in the last `hold` before `released`: for a late phrase

    /** A reading arrived; returns the rows that are now old enough to write, in time order. */
    fun add(r: Reading): List<NoteRow> {
        held.add(NoteRow(r.t, r, ""))
        return release(r.t.addingTimeInterval(-hold))
    }

    /** A phrase was recognised; returns a row at once only when the phrase is late (its rows are written already). */
    fun add(p: NotePhrase): List<NoteRow> {
        // Foundation's .whitespacesAndNewlines: the Unicode space separators and the line and paragraph separators
        val text = p.text.trim { it.isWhitespace() || Character.isSpaceChar(it) }
        if (text.isEmpty()) return emptyList()
        val rel = released
        if (rel != null && p.start < rel) {
            val r = written.minByOrNull { Math.abs(it.t.timeIntervalSince(p.start)) }
            val near = if (r != null && Math.abs(r.t.timeIntervalSince(p.start)) <= maxGap) r else null
            return listOf(NoteRow(near?.t ?: p.start, near, text))
        }
        phrases.add(NotePhrase(p.start, text))
        return emptyList()
    }

    /** The recording ends: every row and every phrase still waiting. */
    fun finish(): List<NoteRow> = release(Instant.MAX)

    /** Places the phrases that began before `cutoff`, then hands out the rows before it. */
    private fun release(cutoff: Instant): List<NoteRow> {
        val alone = ArrayList<NoteRow>()
        val keep = ArrayList<NotePhrase>()
        for (p in phrases.sortedBy { it.start }) {           // spoken order, whatever order they were recognised in
            if (!(p.start < cutoff)) {
                keep.add(p)
                continue
            }
            val i = nearest(p.start)
            if (i != null && Math.abs(held[i].time.timeIntervalSince(p.start)) <= maxGap) {
                held[i].note = if (held[i].note.isEmpty()) p.text else held[i].note + " / " + p.text
            } else {
                alone.add(NoteRow(p.start, null, p.text))
            }
        }
        phrases = keep
        val idx = held.indexOfFirst { it.time >= cutoff }
        val n = if (idx >= 0) idx else held.size
        val out = (held.subList(0, n) + alone).sortedBy { it.time }
        held.subList(0, n).clear()
        val lastRow = out.lastOrNull()
        if (lastRow != null) {
            val prev = released ?: lastRow.time
            released = if (prev > lastRow.time) prev else lastRow.time
        }
        val rel = released
        if (rel != null) {
            val from = rel.addingTimeInterval(-hold)
            written = (written + out.mapNotNull { it.reading }).filter { it.t >= from }
        }
        return out
    }

    private fun nearest(t: Instant): Int? =
        held.indices.minByOrNull { Math.abs(held[it].time.timeIntervalSince(t)) }
}

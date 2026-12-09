// CSV recording of the readings with their time (ports Model/Recorder.swift, companion record.Session.start_recording),
// into the app's files/121GW folder, from which the Log page shares and deletes them.  Which readings get a row is the
// logging trigger's choice (LogTrigger.kt of the kit; by default every reading).  With voice notes the file has a "note"
// column: the rows go through a NotePlacer, which holds them a few seconds so a phrase lands in its row.

package io.github.zombu4.meter121.model

import android.content.Context
import io.github.zombu4.meter121.kit.CSVFormat
import io.github.zombu4.meter121.kit.LogTrigger
import io.github.zombu4.meter121.kit.LogTriggerMode
import io.github.zombu4.meter121.kit.NotePhrase
import io.github.zombu4.meter121.kit.NotePlacer
import io.github.zombu4.meter121.kit.NoteRow
import io.github.zombu4.meter121.kit.Reading
import io.github.zombu4.meter121.kit.Session
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

class Recorder(private val context: Context) {
    var url: File? = null
        private set
    var rows = 0
        private set
    var start: Instant? = null
        private set
    var notes = 0
        private set

    private var out: FileOutputStream? = null
    private var format = CSVFormat.COMMA
    private val pending = StringBuilder()
    private var placer: NotePlacer? = null              // voice notes: rows wait here for their phrases
    private var trigger = LogTrigger()                  // which readings get a row

    val folder: File get() = recordingsFolder(context)

    val active: Boolean get() = out != null

    @Throws(java.io.IOException::class)
    fun begin(format: CSVFormat, withNotes: Boolean = false, trigger: LogTrigger = LogTrigger()): File {
        val current = url
        if (current != null && out != null) return current
        val dir = folder
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("the folder for the recordings could not be created")
        val now = Instant.now()
        val u = File(dir, Session.recordingName(now))
        val header = Session.csvLine(if (withNotes) Session.csvHeaderNotes else Session.csvHeader, format)
        u.writeBytes(header.toByteArray(Charsets.UTF_8))
        out = FileOutputStream(u, true)
        this.format = format
        url = u
        rows = 0
        start = now
        pending.setLength(0)
        this.trigger = trigger
        placer = if (withNotes) NotePlacer() else null
        notes = 0
        return u
    }

    /**
     * A reading with its limit verdict (null without a limit); written when the trigger says so.  In voice mode every
     * reading goes to the placer and the rows without a note are dropped when it hands them out.
     */
    fun add(r: Reading, verdict: String? = null) {
        if (out == null || !trigger.accept(r, verdict)) return
        if (trigger.mode != LogTriggerMode.VOICE) rows += 1
        val p = placer
        if (p != null) {
            write(p.add(r))
        } else {
            pending.append(Session.csvRow(r, format))
        }
        // every row goes to the file at once: a crash or the system ending the app loses no row (with the earlier
        // 50 rows / 1 s rule an accepted row could wait in memory until the next accepted one, minutes with a sparse trigger)
        flush()
    }

    /** A voice note; it is written with its row (or alone, when it came too late for it). */
    fun add(p: NotePhrase) {
        val pl = placer
        if (out == null || pl == null) return
        notes += 1
        write(pl.add(p))
        flush()
    }

    private fun write(rowsOut: List<NoteRow>) {
        for (row in rowsOut) {
            if (trigger.mode == LogTriggerMode.VOICE && !LogTrigger.keepsVoiceRow(row)) continue
            if (trigger.mode == LogTriggerMode.VOICE && row.reading != null) rows += 1
            pending.append(Session.csvRow(row, format))
        }
    }

    /** Ends the recording: the rows still held are written, the file is closed; returns the file. */
    fun end(): File? {
        placer?.let { write(it.finish()) }
        placer = null
        flush()
        try {
            out?.close()
        } catch (_: java.io.IOException) {
            // the file is as complete as the disk allowed
        }
        out = null
        return url
    }

    private fun flush() {
        val o = out ?: return
        if (pending.isEmpty()) return
        val at = try { o.channel.position() } catch (_: java.io.IOException) { null }
        try {
            o.write(pending.toString().toByteArray(Charsets.UTF_8))
            o.flush()
        } catch (_: java.io.IOException) {
            // a full disk: the rows stay in memory and are tried again at the next flush; the file is cut back to where
            // the write began, so a part written before the failure is not written twice
            if (at != null) try { o.channel.truncate(at) } catch (_: java.io.IOException) { }
            return
        }
        pending.setLength(0)
    }

    /** A recording in the folder. */
    data class RecordingFile(val file: File, val size: Long, val date: Instant) {
        val name: String get() = file.name
    }

    companion object {
        fun recordingsFolder(context: Context): File = File(context.filesDir, "121GW")

        /** The recordings in the folder, newest first (at most 50). */
        fun list(context: Context): List<RecordingFile> {
            val items = recordingsFolder(context).listFiles() ?: return emptyList()
            return items.filter { it.isFile && it.extension.lowercase() == "csv" }
                .map { RecordingFile(it, it.length(), Instant.ofEpochMilli(it.lastModified())) }
                .sortedByDescending { it.date }
                .take(50)
        }
    }
}

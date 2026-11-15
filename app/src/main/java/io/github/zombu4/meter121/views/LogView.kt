// LOG (ports Views/LogView.swift): start / stop a CSV recording of the readings, and the recordings in the app's
// files/121GW folder, each to share (the Android share sheet) or delete.  Trigger: which readings get a row, by the
// meter's own rules (interval, on change, on limit verdict) or by voice (LogTrigger.kt of the kit; issue 40).  Voice
// notes: what is said while recording goes into a "note" column of the file, recognised on the phone by Android's
// on-device speech recognition (VoiceNotes.kt).

package io.github.zombu4.meter121.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.LogTrigger
import io.github.zombu4.meter121.kit.LogTriggerMode
import io.github.zombu4.meter121.model.Recorder
import kotlinx.coroutines.launch
import java.io.File
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
fun LogView() {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val context = LocalContext.current
    val c = bench()
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf(Recorder.list(context)) }
    var error by remember { mutableStateOf<String?>(null) }
    var toDelete by remember { mutableStateOf<File?>(null) }
    val closing = meter.recordingClosing
    val busy = meter.recording || closing

    LaunchedEffect(meter.recording, meter.recordingClosing) { files = Recorder.list(context) }

    fun start() {
        scope.launch {
            try {
                meter.startRecording()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message
            }
        }
    }

    BenchPage("Log") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Caption(if (meter.recording) "Recording" else if (closing) "Writing the last note" else "Not recording")
                val f = meter.recordingFile
                if (meter.recording && f != null) {
                    Text(f.name, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    val since = meter.recordingStart?.let { " since " + TIME.format(it) } ?: ""
                    Footnote(
                        "${meter.recordingRows} readings" + (if (meter.voiceListening) " · ${meter.voiceNotes} notes" else "") + since,
                    )
                } else {
                    Footnote("The readings the trigger below picks, with their time, go to a CSV file.")
                }
            }
            Spacer(Modifier.width(12.dp))
            BenchButton(
                if (meter.recording) "Stop" else "Record",
                onClick = {
                    error = null
                    if (meter.recording) {
                        meter.stopRecording()
                    } else if (meter.prefs.voiceNotes && !actions.hasMicrophone()) {
                        // voice notes need the microphone: asked once, with an explanation
                        actions.requestMicrophone { granted ->
                            if (granted) start() else error = "Voice notes need the microphone: allow it in Settings › Apps › 121GW Companion › Permissions."
                        }
                    } else {
                        start()
                    }
                },
                accent = !meter.recording,
                enabled = !closing,
            )
        }
        Box(Modifier.alpha(if (busy) 0.4f else 1f)) {
            ToggleRow(
                "Voice notes",
                "While recording, what you say is written into a \"note\" column next to the readings. " +
                    "Recognised on this phone only; no audio is kept.",
                meter.prefs.voiceNotes,
                { on ->
                    var p = meter.prefs.copy(voiceNotes = on)
                    if (!on && p.logTrigger == LogTriggerMode.VOICE) p = p.copy(logTrigger = LogTriggerMode.EVERY)   // voice needs the notes
                    meter.prefs = p
                },
                enabled = !busy,
                bold = true,
            )
        }
        TriggerSection(busy)
        if (meter.voiceStatus.isNotEmpty()) Footnote(meter.voiceStatus)
        if (meter.voiceListening) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                BenchIconView(BenchIcon.Mic, Bench.yellow, size = 16.dp)
                Footnote(if (meter.voiceHeard.isEmpty()) "Listening…" else "“${meter.voiceHeard}”")
            }
        }
        error?.let { Footnote(it, color = Bench.bad) }
        Hairline()
        Caption("Recordings")
        if (files.isEmpty()) Footnote("No recordings yet.")
        for (f in files) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(f.name, fontSize = 14.sp)
                    SmallText(byteCount(f.size) + " · " + DATE_TIME.format(f.date))
                }
                Box(Modifier.clickable { actions.share(f.file, "text/csv") }.padding(6.dp)) {
                    BenchIconView(BenchIcon.Share, Bench.yellow, size = 22.dp)
                }
                val isCurrent = meter.recording && f.file == meter.recordingFile
                Box(Modifier.padding(start = 6.dp).alpha(if (isCurrent) 0.4f else 1f).clickable(enabled = !isCurrent) { toDelete = f.file }.padding(6.dp)) {
                    BenchIconView(BenchIcon.Trash, Bench.yellow, size = 22.dp)
                }
            }
            Hairline()
        }
    }
    toDelete?.let { f ->
        ActionSheet(
            "Delete this recording?", f.name,
            listOf(SheetAction("Delete", destructive = true) { f.delete(); toDelete = null; files = Recorder.list(context) }),
            onDismiss = { toDelete = null },
        )
    }
}

private val TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())
private val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneId.systemDefault())

/**
 * The trigger: which readings get a row.  The interval and the threshold start from the meter's In and Ch (last
 * settings read), else 1 s and 10; what the user types stays.
 */
@Composable
private fun TriggerSection(busy: Boolean) {
    val meter = LocalMeter.current
    val c = bench()
    val mode = meter.prefs.logTrigger
    var menu by remember { mutableStateOf(false) }
    Hairline()
    Row(Modifier.fillMaxWidth().alpha(if (busy) 0.4f else 1f).clickable(enabled = !busy) { menu = true }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Trigger")
        Spacer(Modifier.weight(1f))
        Box {
            Text(mode.label + "  ⌃⌄", color = Bench.yellow)
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (m in LogTriggerMode.entries) {
                    DropdownMenuItem(
                        text = { Text(m.label) },
                        onClick = {
                            menu = false
                            var p = meter.prefs.copy(logTrigger = m)
                            if (m == LogTriggerMode.VOICE) p = p.copy(voiceNotes = true)      // on voice needs the voice notes: this switches them on
                            meter.prefs = p
                        },
                    )
                }
            }
        }
    }
    if (mode == LogTriggerMode.INTERVAL || mode == LogTriggerMode.CHANGE || mode == LogTriggerMode.LIMIT) {
        NumberField(
            if (mode == LogTriggerMode.INTERVAL) "Interval (s, 0 = every reading)" else "Also every (s, 0 = off)", LogTrigger.intervalRange,
            meter.prefs.triggerInterval, busy,
        ) { meter.prefs = meter.prefs.copy(logInterval = it) }
    }
    if (mode == LogTriggerMode.CHANGE) {
        NumberField("Threshold (counts)", LogTrigger.thresholdRange, meter.prefs.triggerChange, busy) { meter.prefs = meter.prefs.copy(logChange = it) }
    }
    Footnote(triggerHelp(mode))
    if (mode == LogTriggerMode.LIMIT && meter.prefs.derived.limit == null) {
        Footnote(
            "No limit is set (Live page, Derived, Options): there is no verdict, so only the first reading" +
                (if (meter.prefs.triggerInterval > 0) " and a row every ${meter.prefs.triggerInterval} s are written." else " is written."),
            color = Bench.bad,
        )
    }
    Hairline()
}

@Composable
private fun NumberField(title: String, range: IntRange, value: Int, busy: Boolean, onValue: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Row(Modifier.fillMaxWidth().alpha(if (busy) 0.4f else 1f), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        BenchTextField(
            text,
            { t ->
                val digits = t.filter { it.isDigit() }.take(4)
                text = digits
                digits.toIntOrNull()?.let { onValue(it.coerceIn(range.first, range.last)) }
            },
            Modifier.width(80.dp),
            keyboardType = KeyboardType.Number,
            textAlign = TextAlign.End,
            mono = true,
        )
    }
}

@Composable
private fun triggerHelp(mode: LogTriggerMode): String {
    val p = LocalMeter.current.prefs
    return when (mode) {
        LogTriggerMode.EVERY -> "A row for every reading."
        LogTriggerMode.INTERVAL -> "A row every ${p.triggerInterval} s" + if (p.triggerInterval == 0) " (every reading)." else "."
        LogTriggerMode.CHANGE ->
            "A row when the reading has changed by ${p.triggerChange} counts (the displayed digits) since the last row, " +
                "checked once a second; a change of mode, unit or range, or between a number and OFL, counts too" +
                (if (p.triggerInterval > 0) ". Also a row every ${p.triggerInterval} s." else ".")
        LogTriggerMode.LIMIT ->
            "A row when the verdict (PASS / HI / LO of your limits) changes" +
                (if (p.triggerInterval > 0) ". Also a row every ${p.triggerInterval} s while the reading is outside the limits." else ".")
        LogTriggerMode.VOICE -> "A row only where a spoken sentence is placed, with its note; switches the voice notes on."
    }
}

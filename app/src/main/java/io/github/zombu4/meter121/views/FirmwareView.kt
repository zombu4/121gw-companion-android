// FIRMWARE (ports Views/FirmwareView.swift): the update notice ("Update both", "Firmware only", "Bootloader only",
// "Later"), the running update, the table of every published release to install (also older ones), and a .bin file of
// your own (companion METER view).  The file is chosen with Android's document picker.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.InstallPlan
import io.github.zombu4.meter121.kit.Releases
import io.github.zombu4.meter121.kit.Version
import io.github.zombu4.meter121.model.InstallPick
import io.github.zombu4.meter121.model.UpdatePhase
import io.github.zombu4.meter121.model.cancelUpdate
import io.github.zombu4.meter121.model.checkRelease
import io.github.zombu4.meter121.model.plan
import io.github.zombu4.meter121.model.runUpdate
import io.github.zombu4.meter121.model.stageFile
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val SHORT_TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
private const val MAX_OWN_FILE = 368_640

@Composable
fun FirmwareSection() {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val c = bench()
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(Releases.Kind.FIRMWARE) }
    var pending by remember { mutableStateOf<Pair<InstallPick, InstallPlan>?>(null) }
    var word by remember { mutableStateOf("") }
    var blVersion by remember { mutableStateOf("") }          // an own bootloader file: its version for the mark (B-A.BC)
    var fileError by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val u = meter.update

    fun ask(pick: InstallPick) {
        val plan = meter.plan(pick)
        plan.refusal?.let {
            fileError = it
            return
        }
        if (plan.needsConfirm) {
            pending = pick to plan
        } else {
            meter.runUpdate(if (pick.kind == Releases.Kind.FIRMWARE) "firmware" else "bootloader", mapOf(pick.kind to pick))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Caption("Firmware updates")
        if (u.active) Running() else Notice()
        if (u.lastTransfer.isNotEmpty()) SmallText("Last transfer: " + u.lastTransfer)
        Hairline()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SegmentedPicker(
                listOf("Firmware" to Releases.Kind.FIRMWARE, "Bootloader" to Releases.Kind.BOOTLOADER), kind, { kind = it },
                Modifier.weight(1f),
            )
            BenchButton(if (checking) "…" else "Refresh list", onClick = {
                checking = true
                scope.launch {
                    meter.checkRelease(force = true)
                    checking = false
                }
            })
        }
        val entries = u.latest[kind] ?: emptyList()
        for (e in entries) ReleaseRow(e, kind, ::ask)
        if (entries.isEmpty()) {
            SmallText(u.checkError.ifEmpty { "The list is read when a meter is connected, and with Refresh list." })
        }
        Row(Modifier.fillMaxWidth()) {
            BenchButton("Install a file of your own…", onClick = {
                fileError = null
                actions.pickFile { name, bytes ->
                    if (bytes == null || bytes.size > MAX_OWN_FILE) {
                        fileError = "the file could not be read or is larger than $MAX_OWN_FILE bytes"
                    } else {
                        val (pick, why) = meter.stageFile(name, bytes)
                        if (pick != null) ask(pick) else fileError = "refused: " + (why ?: "")
                    }
                }
            }, enabled = meter.connected && !u.active)
        }
        fileError?.let { Footnote(it, color = Bench.bad) }
        u.appNewer?.let { a ->
            Text(
                "A newer version of this app exists: ${a.text}", fontSize = 13.sp, color = Bench.yellow,
                modifier = Modifier.clickable { actions.openUrl(a.url) },
            )
        }
    }
    pending?.let { (pick, plan) ->
        BenchSheet("Check first", onDismiss = { pending = null; word = "" }, leading = "Cancel" to { pending = null; word = "" }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Install ${plan.label} as ${plan.kind.rawValue}?", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                for (w in plan.warnings) Text(w, fontSize = 16.sp)
                val needVer = pick.kind == Releases.Kind.BOOTLOADER && pick.expect == null
                val ver = blVersion.trim()
                if (needVer) {
                    Text("Version of this bootloader, as its build prints it (it goes into the bootloader mark the meter reports):", fontSize = 16.sp)
                    BenchTextField(
                        blVersion, { blVersion = it }, Modifier.fillMaxWidth().border(1.dp, c.hairline, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
                        placeholder = "B-1.18", capitalization = KeyboardCapitalization.Characters,
                    )
                }
                BenchTextField(
                    word, { word = it }, Modifier.fillMaxWidth().border(1.dp, c.hairline, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
                    placeholder = "Type ${InstallPlan.word} to go on", capitalization = KeyboardCapitalization.Characters,
                )
                BenchButton("Install", onClick = {
                    val p = if (needVer) InstallPick(pick.kind, ver, pick.tag, pick.data, ver) else pick
                    meter.runUpdate(if (pick.kind == Releases.Kind.FIRMWARE) "firmware" else "bootloader", mapOf(pick.kind to p))
                    pending = null
                    word = ""
                    blVersion = ""
                }, accent = true, enabled = word == InstallPlan.word && (!needVer || Version.bootloaderMark(ver) != null))
            }
        }
    }
}

/** What is on offer, or the result of the last update, or when the list was read. */
@Composable
private fun Notice() {
    val meter = LocalMeter.current
    val u = meter.update
    val c = bench()
    when {
        u.phase == UpdatePhase.AVAILABLE && !u.later -> {
            val parts = listOfNotNull(u.firmware?.let { "firmware ${it.text}" }, u.bootloader?.let { "bootloader ${it.text}" })
            Text("Newer: " + parts.joinToString(" and "), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (meter.bootloader == "EEV" && u.firmware != null) {
                Footnote("This meter has EEVblog's bootloader: the firmware goes to the SD card on the page Ld-bt, then the key sequence installs it.")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (u.firmware != null && u.bootloader != null) BenchButton("Update both", onClick = { meter.runUpdate("both") }, accent = true)
                if (u.firmware != null) BenchButton("Firmware only", onClick = { meter.runUpdate("firmware") }, accent = u.bootloader == null)
                if (u.bootloader != null) BenchButton("Bootloader only", onClick = { meter.runUpdate("bootloader") })
                BenchButton("Later", onClick = { u.later = true })
            }
        }
        u.phase == UpdatePhase.DONE -> Footnote("Update done." + if (u.message.isEmpty()) "" else " " + u.message, color = c.ink)
        u.phase == UpdatePhase.ERROR -> Footnote("Update stopped: " + u.message, color = Bench.bad)
        else -> {
            val checked = u.checked
            if (checked != null) Footnote("Up to date (checked ${SHORT_TIME.format(checked)}).")
            else if (u.checkError.isNotEmpty()) Footnote(u.checkError)
        }
    }
}

/** The running update: its step, the progress and Cancel. */
@Composable
private fun Running() {
    val meter = LocalMeter.current
    val u = meter.update
    val label = when (u.phase) {
        UpdatePhase.DOWNLOADING -> u.message
        UpdatePhase.WAITING_LD -> "Show the SETUP page Ld-bt on the meter (Bluetooth on, logging off) to receive ${u.step}."
        UpdatePhase.RESTARTING -> "The meter restarts: ${u.message}."
        UpdatePhase.SENDING -> "Sending ${u.step}…"
        else -> u.message
    }
    Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    if (u.phase == UpdatePhase.SENDING) {
        BenchProgress(u.done.toDouble() / maxOf(1, u.total).toDouble())
        SmallText("${u.done} of ${u.total} bytes", mono = true)
    } else {
        BenchSpinner()
    }
    SmallText("Keep the phone near the meter and this app open until the update is done.")
    BenchButton("Cancel", onClick = { meter.cancelUpdate() })
}

@Composable
private fun ReleaseRow(e: Releases.Entry, kind: Releases.Kind, ask: (InstallPick) -> Unit) {
    val meter = LocalMeter.current
    val pick = InstallPick(kind, e.text, e.tag, null, e.text)
    val plan = meter.plan(pick)
    val names = mapOf(
        InstallPlan.Relation.NEWER to "newer", InstallPlan.Relation.SAME to "installed", InstallPlan.Relation.OLDER to "older",
        InstallPlan.Relation.UNKNOWN to "unknown", InstallPlan.Relation.CUSTOM to "",
    )
    val relation = if (plan.needsMeter) "connect the meter" else if (plan.refusal != null) "refused" else names[plan.relation] ?: ""
    val action = when (plan.relation) {
        InstallPlan.Relation.SAME -> "Reinstall"
        InstallPlan.Relation.OLDER -> "Go back..."
        else -> "Install"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(e.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
            SmallText(listOf(e.published, relation).filter { it.isNotEmpty() }.joinToString(" · "))
        }
        Spacer(Modifier.padding(4.dp))
        BenchButton(action, onClick = { ask(pick) }, enabled = plan.refusal == null && !meter.update.active)
    }
}

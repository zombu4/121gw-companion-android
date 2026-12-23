// MODULE: the BLE112 module with our module firmware (companion MODULE page): its state, its settings, a backup of its
// flash and the install of a module firmware file through the meter.  The page is offered only for that module.  The
// file is chosen with Android's document picker.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.BluetoothModule
import io.github.zombu4.meter121.kit.Module
import io.github.zombu4.meter121.model.MODULE_WORD
import io.github.zombu4.meter121.model.MeterController
import io.github.zombu4.meter121.model.moduleApply
import io.github.zombu4.meter121.model.moduleBackup
import io.github.zombu4.meter121.model.moduleInstall
import io.github.zombu4.meter121.model.moduleRead
import io.github.zombu4.meter121.model.moduleStage

/** True when the Module page is offered: our module firmware is connected, or a step of the page is running. */
fun moduleShown(meter: MeterController): Boolean =
    meter.modulePage.busy || (meter.connected && meter.link.module == BluetoothModule.OWN)

private fun powerText(p: Int): String = if (p == Module.powerAuto) "auto" else p.toString()

@Composable
fun ModuleView() {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val c = bench()
    val m = meter.modulePage
    val idle = !m.busy && meter.connected
    // the settings fields start from the module's settings each time they are read
    val read = m.settings
    var name by remember(read) { mutableStateOf(read?.name ?: "") }
    var power by remember(read) { mutableIntStateOf(read?.power ?: Module.powerAuto) }
    var speed by remember(read) { mutableIntStateOf(read?.speed ?: Module.speeds[0]) }
    var powerMenu by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var word by remember { mutableStateOf("") }

    BenchPage("Module", statusBarInset = false) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption("Module", Modifier.weight(1f))
            BenchButton("Read", onClick = { meter.moduleRead() }, accent = true, enabled = idle)
        }
        Footnote(
            "Our firmware of the meter's BLE112 module: its state, its settings, and whether this meter follows its speed and " +
                "writes its firmware.",
        )
        if (m.busy) {
            Text(m.op + ": " + m.message.ifEmpty { "…" }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            val p = m.progress
            if (p != null) BenchProgress(p) else BenchSpinner()
            SmallText("Keep the phone near the meter and this app open until the step is done.")
        } else {
            m.error?.let { Footnote("Failed: $it", color = Bench.bad) }
            if (m.error == null && m.message.isNotEmpty()) Footnote(m.message, color = c.ink)
        }
        Column {
            ValueRow("Firmware", meter.link.stats.moduleVersion?.ifEmpty { "before M-1.00" } ?: "—")
            m.state?.let { s ->
                ValueRow("Speed", s.speed?.toString() ?: "—")
                ValueRow("Signal", s.rssi?.let { "$it dBm" } ?: "none")
                ValueRow("Last link end", s.endText)
                for (count in s.counters.filter { it.count != 0 }) ValueRow(count.name, count.count.toString())
            }
            ValueRow(
                "Meter follows",
                when (m.follow) {
                    null -> "—"
                    true -> "yes: speed changes and firmware installs"
                    false -> "no (firmware F-1.51 built with BLE_BAUD_PROBE = 1 needed)"
                },
            )
            m.status?.let { s ->
                val (run, readOut) = Module.statusParts(s.readOut)
                ValueRow("Last read-out", Module.readOutText(readOut) + " (run $run)")
                ValueRow("Last write", Module.writeText(Module.statusParts(s.write).second))
            }
        }
        Hairline()
        Caption("Settings")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Name", Modifier.weight(1f), fontSize = 14.sp, color = c.dim)
            BenchTextField(
                name, { if (it.length <= Module.nameMax) name = it },
                Modifier.weight(2f).border(1.dp, c.hairline, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Transmit power", Modifier.weight(1f), fontSize = 14.sp, color = c.dim)
            Column {
                BenchButton(powerText(power), onClick = { powerMenu = true })
                DropdownMenu(expanded = powerMenu, onDismissRequest = { powerMenu = false }) {
                    for (v in listOf(Module.powerAuto) + (0..15)) {
                        DropdownMenuItem(text = { Text(powerText(v)) }, onClick = { powerMenu = false; power = v })
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Speed", Modifier.weight(1f), fontSize = 14.sp, color = c.dim)
            SegmentedPicker(Module.speeds.map { it.toString() to it }, speed, { speed = it }, Modifier.weight(2f))
        }
        SmallText(
            "A new speed: the app leaves the meter for 25 s while the meter switches the module off and on, then connects " +
                "again and checks it. The meter must follow the module's speed (see Module).",
        )
        Row(Modifier.fillMaxWidth()) {
            BenchButton("Apply", onClick = { meter.moduleApply(power, speed, name) }, accent = true, enabled = idle && read != null)
        }
        Hairline()
        Caption("Firmware")
        Footnote(
            "Needs the meter's debug wires to the module. A backup reads the whole module to the card (${Module.backupName}) and " +
                "copies it here; an install makes such a backup first, then writes the chosen file. Both need a Read that shows " +
                "the meter follows.",
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BenchButton("Backup", onClick = { meter.moduleBackup() }, enabled = idle && m.follow == true)
            m.backup?.let { b ->
                LinkButton("Share", onClick = { actions.share(b.file, "application/octet-stream") })
            }
        }
        SmallText(m.backup?.let { "backup: ${it.file.name} (the app's folder 121GW/module)" } ?: "no backup of this module yet")
        Row(Modifier.fillMaxWidth()) {
            BenchButton("Choose file…", onClick = { actions.pickFile { n, bytes -> meter.moduleStage(n, bytes) } }, enabled = !m.busy)
        }
        m.staged?.let { SmallText(it.name + if (it.ours) " (our module firmware)" else " (a backup)") }
        Row(Modifier.fillMaxWidth()) {
            BenchButton(
                "Install", onClick = { confirming = true }, accent = true,
                enabled = idle && m.staged != null && m.follow == true,
            )
        }
        SmallText(Module.recovery)
    }

    val file = m.staged
    if (confirming && file != null) {
        val close = { confirming = false; word = "" }
        BenchSheet("Check first", onDismiss = close, leading = "Cancel" to close) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Write ${file.name} to the Bluetooth module?", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "A backup of the module is made first. Then the meter writes the module through its debug wires; the " +
                        "module's Bluetooth is off meanwhile and the app connects again afterwards.",
                    fontSize = 16.sp,
                )
                Text(
                    "If the write stops after the module was erased: take the meter's batteries out and in again, with BLEF.BIN, " +
                        "BLEF.RUN and BLE112.BIN still on the card.",
                    fontSize = 16.sp,
                )
                BenchTextField(
                    word, { word = it }, Modifier.fillMaxWidth().border(1.dp, c.hairline, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
                    placeholder = "Type $MODULE_WORD to go on", capitalization = KeyboardCapitalization.Characters,
                )
                BenchButton("Install", onClick = {
                    meter.moduleInstall(word)
                    close()
                }, accent = true, enabled = word == MODULE_WORD)
            }
        }
    }
}

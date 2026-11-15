// METER SETTINGS and APP SETTINGS (ports Views/MeterSettingsView.swift and Views/SettingsView.swift).
//
// METER SETTINGS: the meter's SETUP settings read and changed from the phone while it shows the page Ld-bt (firmware
// F-1.05 or newer): each row with its full name, the meter's page and the value as the meter shows it (GitHub issue 35).
// APP SETTINGS: this app's own settings (the meter's SETUP settings are on the meter): CSV format, colours, time server
// and clock on connect, extended diagnosis, the offline window, reset.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.SettingItem
import io.github.zombu4.meter121.model.AppTheme
import io.github.zombu4.meter121.model.Preferences
import io.github.zombu4.meter121.model.UpdateCheck
import io.github.zombu4.meter121.model.settingsGet
import io.github.zombu4.meter121.model.settingsPut
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun MeterSettingsView() {
    val meter = LocalMeter.current
    val c = bench()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    fun run(f: suspend () -> Unit) {
        busy = true
        scope.launch {
            f()
            busy = false
        }
    }

    BenchPage("Meter settings", statusBarInset = false) {
        meter.lockReason?.let { NoteText(it) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BenchButton(
                if (meter.settings.items.isEmpty()) "Read settings" else "Read again",
                onClick = { run { meter.settingsGet() } }, accent = true, enabled = meter.lockReason == null && !busy,
            )
            Spacer(Modifier.weight(1f))
            if (busy) BenchSpinner()
        }
        meter.settings.error?.let { Footnote(it, color = Bench.bad) }
        for (item in meter.settings.items) {
            SettingRow(item, enabled = meter.lockReason == null && !busy) { v -> run { meter.settingsPut(item.id, v) } }
            Hairline()
        }
        SmallText("Each change is written as the meter's own page stores it, then read back. Calibration, the serial number and the rotary memory cannot be reached.")
    }
}

/** One setting: its full name and page, and its value as a menu (few values) or a stepper (many). */
@Composable
private fun SettingRow(item: SettingItem, enabled: Boolean, set: (Int) -> Unit) {
    val c = bench()
    var menu by remember { mutableStateOf(false) }

    fun shown(v: Int): String {
        item.texts?.let { return it[v - item.min] }
        val x = v.toDouble() * item.scale
        val num = if (item.scale < 1) String.format(Locale.US, "%.1f", x) else String.format(Locale.US, "%.0f", x)
        return num + (item.unit?.let { if (it.isEmpty()) "" else " $it" } ?: "")
    }

    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.name, fontSize = 14.sp)
            SmallText(item.tag)
        }
        if (item.texts != null && item.max - item.min < 8) {
            Box {
                Text(
                    item.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Bench.yellow,
                    modifier = Modifier.clickable(enabled = enabled) { menu = true },
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for (v in item.min..item.max) {
                        DropdownMenuItem(text = { Text(shown(v)) }, onClick = { menu = false; if (v != item.value) set(v) })
                    }
                }
            }
        } else {
            Text(shown(item.value), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, style = Tabular, modifier = Modifier.padding(end = 12.dp))
            BenchStepper(
                onDecrement = { if (item.value > item.min) set(item.value - 1) },
                onIncrement = { if (item.value < item.max) set(item.value + 1) },
                enabled = enabled,
            )
        }
    }
}

/** App settings (a Form): recordings, colours, meter clock, firmware updates, diagnosis, reset. */
@Composable
fun SettingsView(onBack: () -> Unit) {
    val meter = LocalMeter.current
    val c = bench()
    var server by remember { mutableStateOf(meter.prefs.ntpServer) }
    var confirmReset by remember { mutableStateOf(false) }
    var csvMenu by remember { mutableStateOf(false) }
    var updMenu by remember { mutableStateOf(false) }

    fun save() {
        val s = server.trim()
        if (s.isNotEmpty()) meter.prefs = meter.prefs.copy(ntpServer = s) else server = meter.prefs.ntpServer
    }
    val saveNow by rememberUpdatedState { save() }
    DisposableEffect(Unit) { onDispose { saveNow() } }

    val p = meter.prefs
    val page = groupPage(c.dark)
    Column(Modifier.fillMaxSize().background(page)) {
        NavBar("Back", null, onBack, background = page)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text("App settings", fontSize = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp))
            FormPage(Modifier.padding(bottom = TAB_BAR_CLEARANCE)) {
                FormSection("Recordings") {
                    Box {
                        Row(Modifier.fillMaxWidth().clickable { csvMenu = true }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("CSV format")
                            Spacer(Modifier.weight(1f))
                            Text((if (p.csvFormat == "semicolon") "; and decimal comma" else ", and decimal point") + "  ⌃⌄", color = Bench.yellow)
                        }
                        DropdownMenu(expanded = csvMenu, onDismissRequest = { csvMenu = false }) {
                            DropdownMenuItem(text = { Text(", and decimal point") }, onClick = { csvMenu = false; meter.prefs = meter.prefs.copy(csvFormat = "comma") })
                            DropdownMenuItem(text = { Text("; and decimal comma") }, onClick = { csvMenu = false; meter.prefs = meter.prefs.copy(csvFormat = "semicolon") })
                        }
                    }
                    Footnote("Recordings are kept in the app's folder; the Log page shares or deletes them.")
                }
                FormSection("Colours") {
                    SegmentedPicker(
                        listOf("System" to AppTheme.SYSTEM, "Dark" to AppTheme.DARK, "Light" to AppTheme.LIGHT), p.theme,
                        { t -> meter.prefs = meter.prefs.copy(theme = t) }, Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    )
                }
                FormSection("Meter clock") {
                    BenchTextField(server, { server = it }, Modifier.fillMaxWidth(), placeholder = "Time server", keyboardType = KeyboardType.Uri, onDone = { save() })
                    Hairline()
                    ToggleRow("Set the clock after every connection", null, p.clockOnConnect, { meter.prefs = meter.prefs.copy(clockOnConnect = it) })
                }
                FormSection("Firmware updates") {
                    Box {
                        Row(Modifier.fillMaxWidth().clickable { updMenu = true }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Check for updates", Modifier.weight(1f))
                            Text(p.updateCheck.label + "  ⌃⌄", color = Bench.yellow)
                        }
                        DropdownMenu(expanded = updMenu, onDismissRequest = { updMenu = false }) {
                            for (u in UpdateCheck.entries) {
                                DropdownMenuItem(text = { Text(u.label) }, onClick = { updMenu = false; meter.prefs = meter.prefs.copy(updateCheck = u) })
                            }
                        }
                    }
                }
                FormSection("Diagnosis") {
                    ToggleRow("Extended diagnosis", null, p.extendedDiagnosis, { meter.prefs = meter.prefs.copy(extendedDiagnosis = it) })
                    Footnote("With firmware F-1.15 or newer the meter counts its link errors; the diagnosis report shows them. Applies from the next connection.")
                    Hairline()
                    ToggleRow("Show \"meter offline\" after a minute", null, p.offlineWindow, { meter.prefs = meter.prefs.copy(offlineWindow = it) })
                }
                FormSection(null) {
                    Text(
                        "Reset all settings", color = Bench.bad,
                        modifier = Modifier.fillMaxWidth().clickable { confirmReset = true }.padding(vertical = 8.dp),
                    )
                }
            }
        }
    }
    if (confirmReset) {
        ActionSheet(
            "Reset all settings of this app?", null,
            listOf(SheetAction("Reset", destructive = true) {
                meter.prefs = Preferences()
                server = meter.prefs.ntpServer
                confirmReset = false
            }),
            onDismiss = { confirmReset = false },
        )
    }
}

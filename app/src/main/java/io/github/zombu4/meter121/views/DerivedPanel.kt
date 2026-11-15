// Derived values on the LIVE page (ports Views/DerivedPanel.swift; companion state.derived): REL in percent, 4-20 / 0-20
// mA loop percent, Pt100 / Pt1000 temperature from ohms (IEC 60751), a limit test with your own limits.  Computed on
// the phone.  With the sheet of the options (loop range, sensor, limits).

package io.github.zombu4.meter121.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.Limit
import io.github.zombu4.meter121.kit.LoopRange
import io.github.zombu4.meter121.kit.PtType
import java.util.Locale

@Composable
fun DerivedPanel() {
    val meter = LocalMeter.current
    val c = bench()
    var editing by remember { mutableStateOf(false) }
    val d = meter.derived
    val o = meter.prefs.derived
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption("Derived")
            Spacer(Modifier.weight(1f))
            LinkButton("Options", onClick = { editing = true })
        }
        Row(Modifier.fillMaxWidth()) {
            DerivedCell("REL", d.relPct?.let { String.format(Locale.US, "%+.3f %%", it) } ?: "—", Modifier.weight(1f))
            DerivedCell("Loop ${o.loopRange.rawValue} mA", d.loopPct?.let { String.format(Locale.US, "%.2f %%", it) } ?: "—", Modifier.weight(1f))
            DerivedCell(o.ptType?.rawValue ?: "Pt", d.ptC?.let { String.format(Locale.US, "%.2f °C", it) } ?: "—", Modifier.weight(1f))
            DerivedCell(
                "Limit", d.verdict ?: "—", Modifier.weight(1f),
                color = if (d.verdict == "PASS") Bench.good else if (d.verdict == null) null else Bench.bad,
            )
        }
    }
    if (editing) DerivedOptionsSheet(onDismiss = { editing = false })
}

@Composable
private fun DerivedCell(k: String, v: String, modifier: Modifier, color: Color? = null) {
    val c = bench()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(k, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = c.dim, maxLines = 1)
        FitText(v, maxSize = 14.sp, minSize = 8.sp, style = Tabular.copy(fontWeight = FontWeight.SemiBold), color = color ?: c.ink)
    }
}

private val UNITS = listOf("V", "mV", "A", "mA", "µA", "Ω", "kΩ", "MΩ", "Hz", "kHz", "nF", "µF", "°C", "°F", "%")

/** The sheet "Derived values": loop range, RTD sensor and the limits of the limit test. */
@Composable
fun DerivedOptionsSheet(onDismiss: () -> Unit) {
    val meter = LocalMeter.current
    val c = bench()
    val limit = meter.prefs.derived.limit
    var lo by remember { mutableStateOf(limit?.lo?.toString() ?: "") }
    var hi by remember { mutableStateOf(limit?.hi?.toString() ?: "") }
    var unit by remember {
        mutableStateOf(limit?.unit ?: (meter.reading?.unit?.takeIf { it in UNITS } ?: "V"))
    }
    var error by remember { mutableStateOf<String?>(null) }
    var unitMenu by remember { mutableStateOf(false) }

    fun num(s: String): Result<Double?> {
        val t = s.trim().replace(",", ".")
        if (t.isEmpty()) return Result.success(null)
        return t.toDoubleOrNull()?.let { Result.success(it) } ?: Result.failure(IllegalArgumentException())
    }

    fun save(): Boolean {
        val l = num(lo)
        val h = num(hi)
        if (l.isFailure || h.isFailure) {
            error = "the limits must be numbers"
            return false
        }
        val lv = l.getOrNull()
        val hv = h.getOrNull()
        if (lv != null && hv != null && lv > hv) {
            error = "the low limit is above the high one"
            return false
        }
        meter.prefs = meter.prefs.copy(derived = meter.prefs.derived.copy(limit = if (lv == null && hv == null) null else Limit(lv, hv, unit)))
        return true
    }

    BenchSheet("Derived values", onDismiss, trailing = "Done" to { if (save()) onDismiss() }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            FormSection("Current loop (DC current modes)") {
                SegmentedPicker(
                    LoopRange.entries.map { (it.rawValue + " mA") to it }, meter.prefs.derived.loopRange,
                    { r -> meter.prefs = meter.prefs.copy(derived = meter.prefs.derived.copy(loopRange = r)) },
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                )
            }
            FormSection("RTD sensor (OHM mode)") {
                SegmentedPicker(
                    listOf<Pair<String, PtType?>>("Off" to null) + PtType.entries.map { it.rawValue to it },
                    meter.prefs.derived.ptType,
                    { p -> meter.prefs = meter.prefs.copy(derived = meter.prefs.derived.copy(ptType = p)) },
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                )
            }
            FormSection("Limit test") {
                BenchTextField(lo, { lo = it }, Modifier.fillMaxWidth(), placeholder = "Low limit", keyboardType = KeyboardType.Decimal)
                Hairline()
                BenchTextField(hi, { hi = it }, Modifier.fillMaxWidth(), placeholder = "High limit", keyboardType = KeyboardType.Decimal)
                Hairline()
                Row(Modifier.fillMaxWidth().clickable { unitMenu = true }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Unit")
                    Spacer(Modifier.weight(1f))
                    Box {
                        Text("$unit  ⌃⌄", color = Bench.yellow)
                        DropdownMenu(expanded = unitMenu, onDismissRequest = { unitMenu = false }) {
                            for (u in UNITS) DropdownMenuItem(text = { Text(u) }, onClick = { unit = u; unitMenu = false })
                        }
                    }
                }
                error?.let { Footnote(it, color = Color(1f, 0.23f, 0.19f)) }
                Hairline()
                Text(
                    "Clear the limits", color = Bench.bad,
                    modifier = Modifier.fillMaxWidth().clickable {
                        meter.prefs = meter.prefs.copy(derived = meter.prefs.derived.copy(limit = null))
                        lo = ""
                        hi = ""
                    }.padding(vertical = 6.dp),
                )
            }
        }
    }
}

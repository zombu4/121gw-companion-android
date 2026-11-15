// LIVE (ports Views/LiveView.swift): the reading drawn as the meter's LCD with its symbols and bargraph, the statistics,
// a short trend and the meter's keys (companion LIVE page).  Portrait: one column.  Landscape (a window lower than 480 dp,
// SwiftUI's compact vertical size class): the display and the keys left, the rest right.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.Bargraph
import io.github.zombu4.meter121.kit.MeterKey
import io.github.zombu4.meter121.kit.Reading
import io.github.zombu4.meter121.model.MeterMode
import kotlinx.coroutines.launch

@Composable
fun LiveView() {
    val meter = LocalMeter.current
    @Suppress("UNUSED_VARIABLE") val refresh = meter.tick        // `stale` depends on the clock: redraw once a second
    val landscape = LocalConfiguration.current.screenHeightDp < 480
    if (landscape) {
        // landscape: the display alone takes the height of the screen, so it goes left and the rest right
        BenchPage("Live", maxWidth = 1100.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                // the display left, the keys at the top right: Android's floating tab bar is taller in landscape than
                // the iPhone's, so keys under the display (as on the iPhone) went under the bar on a 411 dp high screen
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LCDPanel(meter.reading, meter.stale, meter.desk, digitHeight = 48.dp, subHeight = 26.dp)
                    meter.link2Note?.let { NoteText(it) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    KeyPad(compact = true)
                    StatsPanel()
                    DerivedPanel()
                    MiniTrend()
                }
            }
        }
    } else {
        BenchPage("Live", footer = { KeyPad() }) {      // the keys stay above the tab bar on every screen height
            LCDPanel(meter.reading, meter.stale, meter.desk)
            meter.link2Note?.let { NoteText(it) }
            StatsPanel()
            DerivedPanel()
            MiniTrend()
        }
    }
}

private val symbolOrder = listOf("AC", "DC", "AUTO", "HOLD", "A-HOLD", "REL", "MIN", "MAX", "AVG", "PEAK", "MEM", "1kHz", "HV", "APO", "BAT", "BT")

/** The LCD: mode, symbols, the main digits with the unit, the sub display and the bargraph. */
@Composable
fun LCDPanel(reading: Reading?, stale: Boolean, desk: Boolean, digitHeight: androidx.compose.ui.unit.Dp = 92.dp, subHeight: androidx.compose.ui.unit.Dp = 34.dp) {
    val c = bench()
    Column(
        Modifier.fillMaxWidth().background(c.panel).border(0.5.dp, c.hairline).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption(reading?.modeName ?: "no reading")
            Spacer(Modifier.weight(1f))
            if (desk) Caption("page Ld: no readings") else if (stale && reading != null) Caption("stale")
        }
        val on = reading?.symbols?.toSet() ?: emptySet()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in symbolOrder) {
                if (s in on) {
                    Text(
                        s, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.Black,
                        modifier = Modifier.background(Bench.yellow).padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            if (on.isEmpty()) Text(" ", fontSize = 11.sp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.Bottom) {
            SevenSegmentText(
                reading?.text ?: "-----",
                Modifier.weight(1f, fill = false),
                lit = if (stale) Bench.yellow.copy(alpha = 0.45f) else Bench.yellow,
                height = digitHeight,
            )
            Text(reading?.unit ?: "", fontSize = 30.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.widthIn(min = 56.dp), maxLines = 1)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            if (reading != null && reading.subText.isNotEmpty()) {
                Caption(reading.subLabel)
                Spacer(Modifier.weight(1f))
                SevenSegmentText(reading.subText, cells = 5, lit = c.ink, height = subHeight)
                Text(reading.subUnit, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.widthIn(min = 34.dp))
            } else {
                Caption("sub display")
                Spacer(Modifier.weight(1f))
                Text("—", color = c.dim)
            }
        }
        BarGraph(reading?.bar)
    }
}

/** The 26-segment bargraph with its sign and full-scale label. */
@Composable
fun BarGraph(bar: Bargraph?) {
    val c = bench()
    val b = bar ?: Bargraph(shown = false, lit = 0, negative = false, label = "")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (b.shown && b.negative) "−" else " ", fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(10.dp))
        Canvas(Modifier.weight(1f).height(14.dp)) {
            val n = 26
            val gap = 2.dp.toPx()
            val w = (size.width - gap * (n - 1)) / n
            for (i in 0 until n) {
                val h = (if (i % 5 == 0) 14.dp else 9.dp).toPx()
                drawRect(
                    if (b.shown && i < b.lit) Bench.yellow else c.segmentOff,
                    Offset(i * (w + gap), size.height - h), Size(maxOf(1.dp.toPx(), w), h),
                )
            }
        }
        Text(
            if (b.shown) b.label else "", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, style = Tabular, color = c.dim,
            modifier = Modifier.width(34.dp), textAlign = TextAlign.End,
        )
    }
}

/** min, max, mean, standard deviation and count of the readings since the mode, unit or range changed. */
@Composable
fun StatsPanel() {
    val meter = LocalMeter.current
    val c = bench()
    val s = meter.session.stats
    val dp = meter.session.statsDP
    val unit = meter.session.last?.unit ?: ""
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption("Statistics")
            Spacer(Modifier.weight(1f))
            LinkButton("Reset", onClick = { meter.resetStats() })
        }
        Row(Modifier.fillMaxWidth()) {
            StatCell("min", formatNumber(s.min, dp), Modifier.weight(1f))
            StatCell("max", formatNumber(s.max, dp), Modifier.weight(1f))
            StatCell("mean", formatNumber(s.mean, (dp ?: 3) + 1), Modifier.weight(1f))
            StatCell("sd", formatNumber(s.sd, (dp ?: 3) + 1), Modifier.weight(1f))
            StatCell("n", s.n.toString(), Modifier.weight(1f))
        }
        if (unit.isNotEmpty()) Text("in $unit; restarts when the mode, unit or range changes", fontSize = 11.sp, color = c.dim)
    }
}

@Composable
private fun StatCell(k: String, v: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(k, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = bench().dim)
        FitText(v, maxSize = 15.sp, minSize = 9.sp, style = Tabular.copy(fontWeight = FontWeight.Medium), color = bench().ink)
    }
}

/** The last minute of the trend, small. */
@Composable
fun MiniTrend() {
    val meter = LocalMeter.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Caption("Trend · last 60 s")
        TrendCanvas(meter.session.trendInScale(), window = 60.0, cursors = null, onCursors = {}, modifier = Modifier.height(110.dp))
    }
}

/**
 * The meter's keys from the phone (companion: RANGE, HOLD, REL, PEAK, MODE, MIN/MAX and MEM long; SETUP after a
 * confirmation, since the meter refuses it while logging and starts an offset calibration in calibration mode).
 */
@Composable
fun KeyPad(compact: Boolean = false) {          // compact (landscape): lower keys, no caption, so they fit beside the display
    val meter = LocalMeter.current
    val c = bench()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var confirmSetup by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val rows = listOf(
        listOf(MeterKey.RANGE, MeterKey.HOLD, MeterKey.REL, MeterKey.PEAK),
        listOf(MeterKey.MODE, MeterKey.MINMAX, MeterKey.MEM, MeterKey.SETUP),
    )

    fun press(k: MeterKey, long: Boolean) {
        busy = true
        error = null
        scope.launch {
            try {
                meter.press(k, long)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message
            }
            busy = false
        }
    }

    val disabled = !meter.connected || meter.desk || meter.mode == MeterMode.BOOTLOADER || busy
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!compact) Caption("Keys · touch and hold for a long press")
        Column(Modifier.alpha(if (!meter.connected || meter.desk) 0.4f else 1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (k in row) {
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = if (compact) 38.dp else 44.dp)
                                .border(1.dp, c.hairline, RoundedCornerShape(50))
                                // a touch under 0.6 s is a tap, a longer one a long press (SwiftUI: onLongPressGesture(0.6))
                                .pointerInput(disabled, k) {
                                    if (disabled) return@pointerInput
                                    awaitEachGesture {
                                        awaitFirstDown()
                                        val t0 = System.currentTimeMillis()
                                        val up = withTimeoutOrNull(600) { waitForUpOrCancellation() }
                                        if (up != null) {
                                            if (k == MeterKey.SETUP) confirmSetup = true else press(k, long = false)
                                        } else if (System.currentTimeMillis() - t0 >= 600) {
                                            press(k, long = true)
                                            waitForUpOrCancellation()
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text(k.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                    }
                }
            }
        }
        error?.let { Text(it, fontSize = 13.sp, color = Bench.bad) }
    }
    if (confirmSetup) {
        ActionSheet(
            "Press SETUP on the meter?",
            "The meter refuses SETUP while it logs, and in calibration mode SETUP starts an offset calibration.",
            listOf(SheetAction("Press SETUP") { confirmSetup = false; press(MeterKey.SETUP, long = false) }),
            onDismiss = { confirmSetup = false },
        )
    }
}

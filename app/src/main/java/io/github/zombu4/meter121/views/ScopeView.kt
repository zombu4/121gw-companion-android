// SCOPE (ports Views/ScopeView.swift): the trend on an oscilloscope grid with a time base and two cursors (time, value
// and frequency differences); the trace breaks where the meter had no value (overload, range change).  Companion SCOPE
// page.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.TrendPoint
import io.github.zombu4.meter121.kit.addingTimeInterval
import io.github.zombu4.meter121.kit.timeIntervalSince
import java.time.Instant
import java.util.Locale

private data class TimeBase(val label: String, val seconds: Double)

private val windows = listOf(
    TimeBase("10 s", 10.0), TimeBase("30 s", 30.0), TimeBase("1 min", 60.0),
    TimeBase("2 min", 120.0), TimeBase("5 min", 300.0), TimeBase("10 min", 600.0),
)

@Composable
fun ScopeView() {
    val meter = LocalMeter.current
    val c = bench()
    var window by remember { mutableStateOf(60.0) }
    var cursors by remember { mutableStateOf<Pair<Double, Double>?>(null) }      // fractions 0..1 of the width
    var frozen by remember { mutableStateOf<List<TrendPoint>?>(null) }
    val points = frozen ?: meter.session.trendInScale()

    BenchPage("Scope") {
        SegmentedPicker(windows.map { it.label to it.seconds }, window, { window = it }, Modifier.fillMaxWidth())
        TrendCanvas(points, window, cursors, { cursors = it }, Modifier.height(300.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BenchButton(if (frozen == null) "Stop" else "Run", onClick = { frozen = if (frozen == null) meter.session.trendInScale() else null }, accent = frozen != null)
            BenchButton(if (cursors == null) "Cursors" else "Cursors off", onClick = { cursors = if (cursors == null) Pair(0.3, 0.7) else null })
            Spacer(Modifier.weight(1f))
            Text(meter.session.last?.unit ?: "", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.dim)
        }
        cursors?.let { CursorReadout(points, window, it) }
        Text(
            "Drag a cursor on the trace to move it. The trace shows the readings of the present mode, unit and range; up to 6000 readings are kept.",
            fontSize = 12.sp, color = c.dim,
        )
    }
}

/** The points of the last `window` seconds and the time of the right edge (the newest point). */
private fun visible(points: List<TrendPoint>, window: Double): Pair<List<TrendPoint>, Instant> {
    val end = points.lastOrNull()?.t ?: Instant.now()
    val start = end.addingTimeInterval(-window)
    val i = points.indexOfFirst { !it.t.isBefore(start) }.let { if (it < 0) points.size else it }
    return points.subList(i, points.size) to end
}

/** The value range of the visible points with 8 % margin (a flat trace gets a small band). */
private fun range(pts: List<TrendPoint>): Pair<Double, Double> {
    val vals = pts.mapNotNull { it.value }
    var lo = vals.minOrNull() ?: return Pair(0.0, 1.0)
    var hi = vals.maxOrNull() ?: return Pair(0.0, 1.0)
    if (hi - lo < 1e-12) {
        val pad = maxOf(Math.abs(hi) * 0.01, 1e-6)
        lo -= pad
        hi += pad
    }
    val pad = (hi - lo) * 0.08
    return Pair(lo - pad, hi + pad)
}

/** The trace on the scope grid (10 x 8 divisions), newest at the right edge; two cursors when `cursors` is set. */
@Composable
fun TrendCanvas(
    points: List<TrendPoint>,
    window: Double,
    cursors: Pair<Double, Double>?,
    onCursors: (Pair<Double, Double>?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = bench()
    val (pts, end) = visible(points, window)
    val (lo, hi) = range(pts)
    Box(
        modifier
            .fillMaxWidth()
            .background(c.panel)
            .border(0.5.dp, c.hairline)
            .pointerInput(cursors != null) {
                // with the cursors on, a touch moves the nearer one (and keeps the page from scrolling)
                if (cursors == null) return@pointerInput
                var current = cursors
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun move(x: Float) {
                        val cur = current ?: return
                        val f = (x / size.width).toDouble().coerceIn(0.0, 1.0)
                        val next = if (Math.abs(f - cur.first) < Math.abs(f - cur.second)) Pair(f, cur.second) else Pair(cur.first, f)
                        current = next
                        onCursors(next)
                    }
                    move(down.position.x)
                    down.consume()
                    do {
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        ev.changes.forEach { if (it.pressed) { move(it.position.x); it.consume() } }
                    } while (ev.changes.any { it.pressed })
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            for (i in 0..10) {
                val x = size.width * i / 10f
                drawLine(c.grid, Offset(x, 0f), Offset(x, size.height), strokeWidth = (if (i == 5) 1.dp else 0.5.dp).toPx())
            }
            for (i in 0..8) {
                val y = size.height * i / 8f
                drawLine(c.grid, Offset(0f, y), Offset(size.width, y), strokeWidth = (if (i == 4) 1.dp else 0.5.dp).toPx())
            }
            val path = Path()
            var pen = false
            for (p in pts) {
                val v = p.value
                if (v == null) {
                    pen = false
                    continue
                }
                val x = (size.width * (1 - end.timeIntervalSince(p.t) / window)).toFloat()
                val y = (size.height * (1 - (v - lo) / (hi - lo))).toFloat()
                if (pen) path.lineTo(x, y) else path.moveTo(x, y)
                pen = true
            }
            drawPath(path, io.github.zombu4.meter121.views.Bench.yellow, style = Stroke(width = 1.5.dp.toPx()))
            if (cursors != null) {
                for (f in listOf(cursors.first, cursors.second)) {
                    val x = (size.width * f).toFloat()
                    drawLine(
                        c.ink.copy(alpha = 0.7f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                    )
                }
            }
        }
        Column(Modifier.fillMaxSize().padding(4.dp)) {
            Text(axis(hi), fontSize = 10.sp, style = Tabular, color = c.dim)
            Spacer(Modifier.weight(1f))
            Text(axis(lo), fontSize = 10.sp, style = Tabular, color = c.dim)
        }
    }
}

private fun axis(v: Double): String = formatG(v, 4)

/** Δt, 1/Δt, the two values and their difference at the cursors. */
@Composable
private fun CursorReadout(points: List<TrendPoint>, window: Double, cursors: Pair<Double, Double>) {
    fun valueAt(f: Double): Pair<Instant, Double?> {
        val (pts, end) = visible(points, window)
        val t = end.addingTimeInterval(-window * (1 - f))
        val near = pts.minByOrNull { Math.abs(it.t.timeIntervalSince(t)) }
        return t to near?.value
    }
    val a = valueAt(minOf(cursors.first, cursors.second))
    val b = valueAt(maxOf(cursors.first, cursors.second))
    val dt = b.first.timeIntervalSince(a.first)
    val av = a.second
    val bv = b.second
    Column(Modifier.fillMaxWidth()) {
        ValueRow("Δt", String.format(Locale.US, "%.3f s", dt))
        ValueRow("1/Δt", if (dt > 0) formatG(1 / dt, 4) + " Hz" else "—")
        ValueRow("A / B", "${av?.let { formatG(it, 6) } ?: "—"} / ${bv?.let { formatG(it, 6) } ?: "—"}")
        ValueRow("ΔV (B − A)", if (av != null && bv != null) formatG(bv - av, 6) else "—")
    }
}

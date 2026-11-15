// The symbols of the app drawn in a Canvas (the iPhone app uses Apple's SF Symbols, which Android does not have):
// gauge, waveform, record, SD card and chip for the tab bar, and share, trash, download, chevron and microphone.
// Each is drawn in a 24 x 24 box scaled to the size asked for.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class BenchIcon { Gauge, Waveform, Record, SdCard, Cpu, Share, Trash, Download, Chevron, Mic }

/** One symbol in `tint`; `cutout` is the colour behind it (the holes of the filled symbols are painted in it). */
@Composable
fun BenchIconView(icon: BenchIcon, tint: Color, modifier: Modifier = Modifier, size: Dp = 24.dp, cutout: Color = Color.Transparent) {
    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / 24f
        when (icon) {
            BenchIcon.Gauge -> gauge(u, tint)
            BenchIcon.Waveform -> waveform(u, tint)
            BenchIcon.Record -> record(u, tint, cutout)
            BenchIcon.SdCard -> sdCard(u, tint, cutout)
            BenchIcon.Cpu -> cpu(u, tint, cutout)
            BenchIcon.Share -> share(u, tint)
            BenchIcon.Trash -> trash(u, tint)
            BenchIcon.Download -> download(u, tint)
            BenchIcon.Chevron -> chevron(u, tint)
            BenchIcon.Mic -> mic(u, tint)
        }
    }
}

private fun DrawScope.line(u: Float, a: Offset, b: Offset, color: Color, width: Float) =
    drawLine(color, a * u, b * u, strokeWidth = width * u, cap = StrokeCap.Round)

private fun round(u: Float, w: Float) = Stroke(width = w * u, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** A ring with ticks around its upper arc and a needle (gauge.with.dots.needle). */
private fun DrawScope.gauge(u: Float, c: Color) {
    drawCircle(c, radius = 10f * u, center = Offset(12f * u, 12f * u), style = round(u, 2f))
    for (i in 0..6) {                                    // dots on the arc from 7 o'clock over the top to 5 o'clock
        val a = (150.0 + i * 40.0) * PI / 180.0
        drawCircle(c, radius = 0.9f * u, center = Offset((12f + 7f * cos(a).toFloat()) * u, (12f + 7f * sin(a).toFloat()) * u))
    }
    line(u, Offset(12f, 13f), Offset(8.6f, 7.8f), c, 2f)
    drawCircle(c, radius = 1.6f * u, center = Offset(12f * u, 13f * u))
}

/** An ECG-like trace (waveform.path.ecg). */
private fun DrawScope.waveform(u: Float, c: Color) {
    val p = Path().apply {
        moveTo(1.5f * u, 13f * u)
        lineTo(7f * u, 13f * u)
        lineTo(9.5f * u, 5f * u)
        lineTo(13f * u, 20f * u)
        lineTo(15.5f * u, 11f * u)
        lineTo(17f * u, 13f * u)
        lineTo(22.5f * u, 13f * u)
    }
    drawPath(p, c, style = round(u, 2.1f))
}

/** A filled disc with a darker centre (record.circle.fill). */
private fun DrawScope.record(u: Float, c: Color, hole: Color) {
    drawCircle(c, radius = 10.5f * u, center = Offset(12f * u, 12f * u))
    drawCircle(hole, radius = 4.6f * u, center = Offset(12f * u, 12f * u))
}

/** A filled SD card with the cut corner and the contacts (sdcard.fill). */
private fun DrawScope.sdCard(u: Float, c: Color, hole: Color) {
    val p = Path().apply {
        moveTo(6f * u, 2f * u)
        lineTo(14.5f * u, 2f * u)
        lineTo(19f * u, 6.5f * u)
        lineTo(19f * u, 21f * u)
        lineTo(6f * u, 21f * u)
        close()
    }
    drawPath(p, c)
    for (i in 0..3) drawRect(hole, Offset((8.4f + i * 2.4f) * u, 3.6f * u), Size(1.2f * u, 4f * u))
}

/** A filled chip with its pins (cpu.fill). */
private fun DrawScope.cpu(u: Float, c: Color, hole: Color) {
    for (i in 0..2) {
        val o = 8.5f + i * 3.5f
        line(u, Offset(o, 1.5f), Offset(o, 5f), c, 1.5f)
        line(u, Offset(o, 19f), Offset(o, 22.5f), c, 1.5f)
        line(u, Offset(1.5f, o), Offset(5f, o), c, 1.5f)
        line(u, Offset(19f, o), Offset(22.5f, o), c, 1.5f)
    }
    drawRoundRect(c, Offset(4.5f * u, 4.5f * u), Size(15f * u, 15f * u), CornerRadius(3f * u))
    drawRoundRect(hole, Offset(8.5f * u, 8.5f * u), Size(7f * u, 7f * u), CornerRadius(1.2f * u), style = round(u, 1.6f))
}

/** A box with an arrow leaving it upwards (square.and.arrow.up). */
private fun DrawScope.share(u: Float, c: Color) {
    val box = Path().apply {
        moveTo(8f * u, 9f * u); lineTo(5f * u, 9f * u); lineTo(5f * u, 21f * u); lineTo(19f * u, 21f * u)
        lineTo(19f * u, 9f * u); lineTo(16f * u, 9f * u)
    }
    drawPath(box, c, style = round(u, 2f))
    line(u, Offset(12f, 15f), Offset(12f, 2.8f), c, 2f)
    line(u, Offset(12f, 2.8f), Offset(8.2f, 6.6f), c, 2f)
    line(u, Offset(12f, 2.8f), Offset(15.8f, 6.6f), c, 2f)
}

/** A bin with a lid (trash). */
private fun DrawScope.trash(u: Float, c: Color) {
    line(u, Offset(4f, 6.5f), Offset(20f, 6.5f), c, 2f)
    line(u, Offset(9.5f, 6.5f), Offset(9.5f, 4f), c, 2f)
    line(u, Offset(14.5f, 6.5f), Offset(14.5f, 4f), c, 2f)
    line(u, Offset(9.5f, 4f), Offset(14.5f, 4f), c, 2f)
    val body = Path().apply {
        moveTo(6f * u, 6.5f * u); lineTo(7f * u, 20.5f * u); lineTo(17f * u, 20.5f * u); lineTo(18f * u, 6.5f * u)
    }
    drawPath(body, c, style = round(u, 2f))
    line(u, Offset(10f, 10f), Offset(10f, 17f), c, 1.8f)
    line(u, Offset(14f, 10f), Offset(14f, 17f), c, 1.8f)
}

/** A circle with an arrow pointing down (arrow.down.circle). */
private fun DrawScope.download(u: Float, c: Color) {
    drawCircle(c, radius = 10f * u, center = Offset(12f * u, 12f * u), style = round(u, 2f))
    line(u, Offset(12f, 6.5f), Offset(12f, 17f), c, 2f)
    line(u, Offset(12f, 17f), Offset(8f, 13f), c, 2f)
    line(u, Offset(12f, 17f), Offset(16f, 13f), c, 2f)
}

/** A chevron pointing right. */
private fun DrawScope.chevron(u: Float, c: Color) {
    val p = Path().apply { moveTo(9f * u, 4f * u); lineTo(17f * u, 12f * u); lineTo(9f * u, 20f * u) }
    drawPath(p, c, style = round(u, 2.4f))
}

/** A filled microphone (mic.fill). */
private fun DrawScope.mic(u: Float, c: Color) {
    drawRoundRect(c, Offset(8.5f * u, 2f * u), Size(7f * u, 12f * u), CornerRadius(3.5f * u))
    val arc = Path().apply {
        moveTo(5.5f * u, 11f * u)
        cubicTo(5.5f * u, 19f * u, 18.5f * u, 19f * u, 18.5f * u, 11f * u)
    }
    drawPath(arc, c, style = round(u, 1.8f))
    line(u, Offset(12f, 17f), Offset(12f, 21f), c, 1.8f)
    line(u, Offset(8.5f, 21.5f), Offset(15.5f, 21.5f), c, 1.8f)
}

// The reading drawn as the meter's seven-segment LCD (ports Views/SevenSegment.swift): each character a cell of
// segments a..g, the decimal point belongs to the cell before it.  Unlit segments are drawn faintly, as on the glass.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One character cell: the character and whether its decimal point is lit. */
data class SegmentCell(val ch: Char, val point: Boolean)

//   aaa
//  f   b
//   ggg
//  e   c
//   ddd
// bit i of a mask lights segment a, b, c, d, e, f, g for i = 0..6
private val masks: Map<Char, Int> = mapOf(
    '0' to 0b0111111, '1' to 0b0000110, '2' to 0b1011011, '3' to 0b1001111, '4' to 0b1100110,
    '5' to 0b1101101, '6' to 0b1111101, '7' to 0b0000111, '8' to 0b1111111, '9' to 0b1101111,
    '-' to 0b1000000, ' ' to 0, 'O' to 0b0111111, 'F' to 0b1110001, 'L' to 0b0111000, 'E' to 0b1111001,
    'A' to 0b1110111, 'P' to 0b1110011, 'U' to 0b0111110, 'n' to 0b1010100, 'r' to 0b1010000, 'd' to 0b1011110,
    'b' to 0b1111100, 'C' to 0b0111001, 'H' to 0b1110110, 'S' to 0b1101101, 't' to 0b1111000, 'o' to 0b1011100,
    'u' to 0b0011100, 'N' to 0b0110111, 'D' to 0b1011110, '_' to 0b0001000,
)

/** (character, point after it) cells, right-aligned in `cells`. */
fun segmentLayout(text: String, cells: Int): List<SegmentCell> {
    var out = ArrayList<SegmentCell>()
    for (ch in text) {
        if (ch == '.' || ch == ',') {
            if (out.isEmpty()) out.add(SegmentCell(' ', true)) else out[out.size - 1] = out[out.size - 1].copy(point = true)
        } else {
            out.add(SegmentCell(ch, false))
        }
    }
    if (out.size < cells) {
        val pad = ArrayList<SegmentCell>()
        repeat(cells - out.size) { pad.add(SegmentCell(' ', false)) }
        pad.addAll(out)
        out = pad
    }
    return out
}

/**
 * `height` is the largest size: on a narrow screen the cells shrink with their proportions kept, so the display never
 * makes the page wider than the screen (6 cells at 92 pt are 386 pt, more than a phone has beside the unit).
 */
@Composable
fun SevenSegmentText(
    text: String,
    modifier: Modifier = Modifier,
    cells: Int = 6,                       // the main display: a sign cell and five digits
    lit: Color = Bench.yellow,
    height: Dp = 96.dp,
) {
    val off = bench().segmentOff
    val used = segmentLayout(text, cells)
    val ratio = used.size * 0.70f          // width / height: each cell 0.58 h wide, 0.12 h apart
    Canvas(
        modifier
            .widthIn(max = height * ratio)
            .aspectRatio(ratio)
            .semantics { contentDescription = text },
    ) {
        val h = size.height
        val w = h * 0.58f
        for ((i, cell) in used.withIndex()) {
            val x0 = i * (w + h * 0.12f)
            val mask = masks[cell.ch] ?: 0
            drawCell(x0, w, h, 0b1111111, off)
            drawCell(x0, w, h, mask, lit)
            val r = h * 0.06f
            // the decimal point: an ellipse in a square of side r (a circle)
            drawCircle(if (cell.point) lit else off, radius = r / 2f, center = Offset(x0 + w + h * 0.03f, h - r * 1.4f + r / 2f))
        }
    }
}

/** The segments of one cell whose bit is set in `mask`, in `color`. */
private fun DrawScope.drawCell(x0: Float, w: Float, h: Float, mask: Int, color: Color) {
    val t = h * 0.09f                      // segment thickness
    val slant = h * 0.08f                  // italic lean of the glass
    val half = h / 2f
    fun pt(x: Float, y: Float) = Offset(x0 + x + slant * (1f - y / h), y)
    fun horizontal(y: Float) = Path().apply {
        val p0 = pt(t * 0.6f, y)
        moveTo(p0.x, p0.y)
        for (p in listOf(pt(t * 1.1f, y - t / 2), pt(w - t * 1.1f, y - t / 2), pt(w - t * 0.6f, y),
                         pt(w - t * 1.1f, y + t / 2), pt(t * 1.1f, y + t / 2))) lineTo(p.x, p.y)
        close()
    }
    fun vertical(x: Float, y0: Float, y1: Float) = Path().apply {
        val p0 = pt(x, y0 + t * 0.6f)
        moveTo(p0.x, p0.y)
        for (p in listOf(pt(x + t / 2, y0 + t * 1.1f), pt(x + t / 2, y1 - t * 1.1f), pt(x, y1 - t * 0.6f),
                         pt(x - t / 2, y1 - t * 1.1f), pt(x - t / 2, y0 + t * 1.1f))) lineTo(p.x, p.y)
        close()
    }
    val segs = listOf(
        horizontal(t / 2),                  // a
        vertical(w - t / 2, 0f, half),      // b
        vertical(w - t / 2, half, h),       // c
        horizontal(h - t / 2),              // d
        vertical(t / 2, half, h),           // e
        vertical(t / 2, 0f, half),          // f
        horizontal(half),                   // g
    )
    for ((i, s) in segs.withIndex()) if (mask and (1 shl i) != 0) drawPath(s, color)
}

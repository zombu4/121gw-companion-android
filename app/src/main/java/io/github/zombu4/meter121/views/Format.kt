// Text helpers of the pages: C's printf("%.Ng") (Java's %g is another format), byte sizes as Apple's ByteCountFormatter
// writes them, and a text that shrinks to the width it gets (SwiftUI's minimumScaleFactor).

package io.github.zombu4.meter121.views

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

/** printf("%.{sig}g"): `sig` significant digits, trailing zeros removed, an exponent for very small or large values. */
fun formatG(v: Double, sig: Int = 4): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v < 0) "-inf" else "inf"
    if (v == 0.0) return if (1.0 / v < 0) "-0" else "0"
    val p = maxOf(1, sig)
    val rounded = BigDecimal(v).round(MathContext(p, RoundingMode.HALF_EVEN))
    val exp = rounded.precision() - rounded.scale() - 1
    if (exp < -4 || exp >= p) {
        val digits = rounded.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
        val mant = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
        val e = abs(exp).toString().padStart(2, '0')
        return (if (v < 0) "-" else "") + mant + "e" + (if (exp < 0) "-" else "+") + e
    }
    val fixed = rounded.setScale(maxOf(0, p - 1 - exp), RoundingMode.HALF_EVEN)
    val text = fixed.toPlainString()
    return if (text.contains('.')) text.trimEnd('0').trimEnd('.') else text
}

/** A size in bytes as ByteCountFormatter(.file) writes it: "Zero KB", "12 KB", "1.5 MB" (decimal units). */
fun byteCount(bytes: Long): String {
    if (bytes == 0L) return "Zero KB"
    val units = listOf("bytes", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1000 && i < units.size - 1) {
        v /= 1000
        i++
    }
    if (i == 0) return "$bytes bytes"
    // one decimal place below 10 (1.5 MB), none above (12 MB); a whole number shows no decimal
    val text = if (v < 10) String.format(Locale.US, "%.1f", v).removeSuffix(".0") else String.format(Locale.US, "%.0f", v)
    return "$text ${units[i]}"
}

/** A one-line text that shrinks (down to `minSize`) to the width it gets. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FitText(text: String, maxSize: TextUnit, minSize: TextUnit, modifier: Modifier = Modifier, style: TextStyle = TextStyle.Default, color: Color = Color.Unspecified) {
    BasicText(
        text,
        modifier = modifier,
        style = style.copy(color = color),
        maxLines = 1,
        softWrap = false,
        autoSize = TextAutoSize.StepBased(minFontSize = minSize, maxFontSize = maxSize, stepSize = 0.5.sp),
    )
}

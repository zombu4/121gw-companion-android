// "Bench instrument" look of the app (ports Views/Theme.swift of the iPhone app): matte black, the 121GW yellow as the
// only accent, hairlines instead of boxes, large tabular digits, an oscilloscope-style grid; no rounded cards, no
// shadows, no decorative gradients.  Light and dark follow the App settings choice (Theme: system, dark, light).
//
// Contents: the colour set (Bench, BenchColors, LocalDark), Hairline, Caption, the pill-shaped BenchButton, ValueRow,
// BenchPage (title row, hairline, scrolling column) and formatNumber.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** The palette of Theme.swift: the colours that do not depend on the colour scheme, and the scheme-dependent ones. */
object Bench {
    val yellow = Color(1.0f, 0.80f, 0.0f)
    val yellowDim = Color(1.0f, 0.80f, 0.0f).copy(alpha = 0.14f)
    val bad = Color(1.0f, 0.33f, 0.27f)
    val good = Color(0.35f, 0.85f, 0.45f)

    private fun white(v: Float) = Color(v, v, v)

    fun background(dark: Boolean) = if (dark) white(0.055f) else white(0.965f)
    fun panel(dark: Boolean) = if (dark) white(0.085f) else Color.White
    fun ink(dark: Boolean) = if (dark) white(0.92f) else white(0.08f)
    fun dim(dark: Boolean) = if (dark) white(0.55f) else white(0.42f)
    fun hairline(dark: Boolean) = if (dark) white(0.20f) else white(0.82f)
    fun grid(dark: Boolean) = if (dark) white(0.16f) else white(0.86f)
    fun segmentOff(dark: Boolean) = if (dark) white(0.12f) else white(0.90f)
}

/** The colours of the colour scheme in force, as one object, so a composable reads `val c = bench()` once. */
class BenchColors(val dark: Boolean) {
    val background = Bench.background(dark)
    val panel = Bench.panel(dark)
    val ink = Bench.ink(dark)
    val dim = Bench.dim(dark)
    val hairline = Bench.hairline(dark)
    val grid = Bench.grid(dark)
    val segmentOff = Bench.segmentOff(dark)
}

/** True while the dark colours are in force (the App settings choice, or the system's when it says "system"). */
val LocalDark = compositionLocalOf { true }

@Composable
fun bench(): BenchColors {
    val dark = LocalDark.current
    return remember(dark) { BenchColors(dark) }
}

/** The root of the app's UI: provides the colour scheme, the base text style (17 sp, as SwiftUI's body) and ink colour. */
@Composable
fun BenchRoot(dark: Boolean, content: @Composable () -> Unit) {
    val ink = Bench.ink(dark)
    CompositionLocalProvider(
        LocalDark provides dark,
        LocalContentColor provides ink,
        LocalTextStyle provides TextStyle(fontSize = 17.sp, color = ink),
    ) { content() }
}

/** A hairline: half a point high in the hairline colour. */
@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(0.5.dp).background(bench().hairline))
}

/** A small upper-case label, as the companion's section heads. */
@Composable
fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(Locale.ROOT),
        modifier = modifier,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp,
        color = bench().dim,
    )
}

/** Footnote text (SwiftUI .footnote, 13 pt) in the dim colour unless another colour is given. */
@Composable
fun Footnote(text: String, modifier: Modifier = Modifier, color: Color = bench().dim) {
    Text(text, modifier = modifier, fontSize = 13.sp, color = color)
}

/** Caption text (SwiftUI .caption, 12 pt). */
@Composable
fun SmallText(text: String, modifier: Modifier = Modifier, color: Color = bench().dim, mono: Boolean = false) {
    Text(
        text, modifier = modifier, fontSize = 12.sp, color = color,
        style = if (mono) TextStyle(fontFeatureSettings = "tnum") else TextStyle.Default,
    )
}

/** Digits of equal width (SwiftUI .monospacedDigit()). */
val Tabular = TextStyle(fontFeatureSettings = "tnum")

/**
 * A flat pill-shaped button with a hairline frame; the accent fills it (BenchButtonStyle).  Pressed: the accent
 * fades to 70 %, a plain button fills with the dim yellow.  Disabled: 40 % opacity.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BenchButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val c = bench()
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val fill = when {
        accent -> Bench.yellow.copy(alpha = if (pressed) 0.7f else 1f)
        pressed -> Bench.yellowDim
        else -> Color.Transparent
    }
    val shape = RoundedCornerShape(50)
    Row(
        modifier
            .alpha(if (enabled) 1f else 0.4f)
            .heightIn(min = 40.dp)
            .clip(shape)
            .background(fill, shape)
            .border(BorderStroke(1.dp, if (accent) Color.Transparent else c.hairline), shape)
            .combinedClickable(interactionSource = source, indication = null, enabled = enabled, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides (if (accent) Color.Black else c.ink),
            LocalTextStyle provides TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (accent) Color.Black else c.ink),
        ) { content() }
    }
}

/** The usual button: a text. */
@Composable
fun BenchButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
) {
    BenchButton(onClick, modifier, accent, enabled, onLongClick) { Text(text, maxLines = 1) }
}

/** A text-only button without a frame (SwiftUI's plain Button in the accent colour: "Reset", "Options"). */
@Composable
fun LinkButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Text(
        text,
        modifier = modifier.alpha(if (enabled) 1f else 0.4f).clickable(enabled = enabled, onClick = onClick),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = Bench.yellow,
    )
}

/** A label / value row with tabular digits. */
@Composable
fun ValueRow(label: String, value: String, modifier: Modifier = Modifier) {
    val c = bench()
    Row(
        modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(label, fontSize = 14.sp, color = c.dim)
        Spacer(Modifier.widthIn(min = 12.dp).weight(1f))
        Text(value, fontSize = 14.sp, style = Tabular, color = c.ink, textAlign = TextAlign.End, modifier = Modifier.weight(2f, fill = false))
    }
}

/**
 * A page: background, the status-bar area, the title row (ConnectBar), a hairline and the scrolling content.  The
 * bottom padding keeps the last row clear of the floating tab bar, which the content scrolls under (as on iOS).
 */
@Composable
fun BenchPage(
    title: String,
    maxWidth: Dp = 720.dp,
    statusBarInset: Boolean = true,      // false when a navigation bar above the page already takes the status-bar area
    // rows kept above the floating tab bar under the scrolling content (the Live page's keys): on a short screen the
    // keys stay in view instead of scrolling under the bar (GitHub issue 44: OnePlus LE2125 with 3-button navigation)
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = bench()
    Column(
        Modifier
            .fillMaxSize()
            .background(c.background)
            .then(if (statusBarInset) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier),
    ) {
        ConnectBar(title)
        Hairline()
        // the scroll area has the full width; the content is one column of at most maxWidth, centred
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = maxWidth).fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content,
            )
            if (footer == null) Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars).height(TAB_BAR_CLEARANCE))
        }
        if (footer != null) {
            Column(
                Modifier.fillMaxWidth().background(c.background),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    Modifier.widthIn(max = maxWidth).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = footer,
                )
                Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars).height(TAB_BAR_CLEARANCE))
            }
        }
    }
}

/** Height the floating tab bar takes at the bottom of every page (bar 56 dp plus its margins). */
val TAB_BAR_CLEARANCE = 72.dp

/** printf("%.*f") of the Swift code: "—" for nil, else the number with dp decimals (default 4). */
fun formatNumber(v: Double?, dp: Int?): String {
    if (v == null) return "—"
    return String.format(Locale.US, "%.${maxOf(0, dp ?: 4)}f", v)
}

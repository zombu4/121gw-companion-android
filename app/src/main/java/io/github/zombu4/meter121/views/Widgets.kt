// Controls of the iPhone app that Android does not have in that form, drawn to look like the SwiftUI ones: the
// segmented picker, the switch, the stepper, grouped form sections, the action sheet (confirmationDialog), the alert with
// a text field, a progress bar and spinner tinted in the accent colour, the sheet (modal page) with its title row, and
// a text field.  Used by every page; the page logic is in the *View.kt files.

package io.github.zombu4.meter121.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale

/** The grouped-list colours of an iOS Form: the group sits a shade lighter than the page. */
private fun groupFill(dark: Boolean) = if (dark) Color(0.11f, 0.11f, 0.118f) else Color.White

/** The background of a page of Form sections. */
fun groupPage(dark: Boolean) = if (dark) Color.Black else Color(0.949f, 0.949f, 0.969f)

// MARK: segmented picker

/** SwiftUI's segmented Picker: a track with the selected segment raised. */
@Composable
fun <T> SegmentedPicker(
    options: List<Pair<String, T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val dark = LocalDark.current
    val track = if (dark) Color(0.463f, 0.463f, 0.502f).copy(alpha = 0.24f) else Color(0.463f, 0.463f, 0.502f).copy(alpha = 0.12f)
    val thumb = if (dark) Color(0.39f, 0.39f, 0.40f) else Color.White
    Row(
        modifier.alpha(if (enabled) 1f else 0.4f).heightIn(min = 32.dp).clip(RoundedCornerShape(9.dp)).background(track).padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((label, value) in options) {
            val on = value == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 28.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (on) thumb else Color.Transparent)
                    .clickable(enabled = enabled, interactionSource = MutableInteractionSource(), indication = null) { onSelect(value) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, color = bench().ink)
            }
        }
    }
}

// MARK: switch and stepper

/** SwiftUI's Toggle switch: 51 x 31, tinted in the accent colour when on. */
@Composable
fun BenchSwitch(checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val dark = LocalDark.current
    val off = if (dark) Color(0.47f, 0.47f, 0.50f).copy(alpha = 0.32f) else Color(0.47f, 0.47f, 0.50f).copy(alpha = 0.16f)
    val track by animateColorAsState(if (checked) Bench.yellow else off, label = "track")
    val x by animateDpAsState(if (checked) 22.dp else 2.dp, label = "knob")
    Box(
        Modifier
            .alpha(if (enabled) 1f else 0.4f)
            .size(51.dp, 31.dp)
            .clip(CircleShape)
            .background(track)
            .clickable(enabled = enabled, interactionSource = MutableInteractionSource(), indication = null) { onChange(!checked) },
    ) {
        Box(Modifier.offset(x = x, y = 2.dp).size(27.dp).clip(CircleShape).background(Color.White))
    }
}

/** A row with a title (and an optional explanation beneath) and a switch at the right (SwiftUI Toggle with a label). */
@Composable
fun ToggleRow(title: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true, bold: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = if (bold) 15.sp else 17.sp, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, color = bench().ink)
            if (detail != null) Footnote(detail)
        }
        Spacer(Modifier.width(12.dp))
        BenchSwitch(checked, onChange, enabled)
    }
}

/** SwiftUI's Stepper: a minus and a plus in one capsule. */
@Composable
fun BenchStepper(onDecrement: () -> Unit, onIncrement: () -> Unit, enabled: Boolean = true) {
    val dark = LocalDark.current
    val fill = if (dark) Color(0.463f, 0.463f, 0.502f).copy(alpha = 0.24f) else Color(0.463f, 0.463f, 0.502f).copy(alpha = 0.12f)
    val ink = bench().ink
    Row(
        Modifier.alpha(if (enabled) 1f else 0.4f).height(IntrinsicSize.Min).clip(RoundedCornerShape(9.dp)).background(fill),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(47.dp, 32.dp).clickable(enabled = enabled, interactionSource = MutableInteractionSource(), indication = null, onClick = onDecrement),
            contentAlignment = Alignment.Center,
        ) { Text("−", fontSize = 20.sp, color = ink) }
        Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 6.dp).background(bench().hairline))
        Box(
            Modifier.size(47.dp, 32.dp).clickable(enabled = enabled, interactionSource = MutableInteractionSource(), indication = null, onClick = onIncrement),
            contentAlignment = Alignment.Center,
        ) { Text("+", fontSize = 20.sp, color = ink) }
    }
}

// MARK: form

/** An iOS Form section: a small header in capitals above a rounded group of rows. */
@Composable
fun FormSection(header: String?, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val dark = LocalDark.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (header != null) Text(header.uppercase(Locale.ROOT), fontSize = 13.sp, color = bench().dim, modifier = Modifier.padding(start = 16.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(groupFill(dark)).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

/** Form sections one under the other, with the page's side margins (the page scrolls and paints the background). */
@Composable
fun FormPage(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        content = content,
    )
}

/** A text field without a frame, in the style of a Form row. */
@Composable
fun BenchTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None,
    textAlign: TextAlign = TextAlign.Start,
    fontSize: Int = 17,
    mono: Boolean = false,
    onDone: (() -> Unit)? = null,
) {
    val c = bench()
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = true,
        textStyle = TextStyle(fontSize = fontSize.sp, color = c.ink, textAlign = textAlign, fontFeatureSettings = if (mono) "tnum" else null),
        cursorBrush = SolidColor(Bench.yellow),
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType, capitalization = capitalization, autoCorrectEnabled = false,
            imeAction = if (onDone != null) ImeAction.Done else ImeAction.Default,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        decorationBox = { inner ->
            Box(Modifier.heightIn(min = 36.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, fontSize = fontSize.sp, color = c.dim.copy(alpha = 0.7f))
                inner()
            }
        },
    )
}

// MARK: progress

/** A thin progress bar in the accent colour (SwiftUI ProgressView(value:) tinted); `fraction` 0..1. */
@Composable
fun BenchProgress(fraction: Double, modifier: Modifier = Modifier) {
    val dark = LocalDark.current
    val f = fraction.coerceIn(0.0, 1.0).toFloat()
    Box(modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(if (dark) Color(0.24f, 0.24f, 0.26f) else Color(0.88f, 0.88f, 0.90f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(f).clip(CircleShape).background(Bench.yellow))
    }
}

/** The indeterminate spinner (SwiftUI ProgressView()). */
@Composable
fun BenchSpinner(modifier: Modifier = Modifier) {
    CircularProgressIndicator(modifier.size(22.dp), color = Bench.yellow, strokeWidth = 2.dp)
}

// MARK: dialogs

/** One action of an action sheet. */
data class SheetAction(val label: String, val destructive: Boolean = false, val onClick: () -> Unit)

/**
 * SwiftUI's confirmationDialog: the question (and an explanation) above the actions, Cancel apart, at the bottom of
 * the screen.
 */
@Composable
fun ActionSheet(title: String, message: String?, actions: List<SheetAction>, onDismiss: () -> Unit) {
    val dark = LocalDark.current
    val panel = if (dark) Color(0.17f, 0.17f, 0.18f) else Color(0.97f, 0.97f, 0.97f)
    val c = bench()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = onDismiss), contentAlignment = Alignment.BottomCenter) {
            Column(Modifier.padding(10.dp).fillMaxWidth().clickable(interactionSource = MutableInteractionSource(), indication = null) {}, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(panel)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.dim, textAlign = TextAlign.Center)
                        if (message != null) Text(message, fontSize = 13.sp, color = c.dim, textAlign = TextAlign.Center)
                    }
                    for (a in actions) {
                        Hairline()
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(interactionSource = MutableInteractionSource(), indication = null) { a.onClick() },
                            contentAlignment = Alignment.Center,
                        ) { Text(a.label, fontSize = 20.sp, color = if (a.destructive) Bench.bad else Bench.yellow) }
                    }
                }
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(14.dp)).background(panel)
                        .clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) { Text("Cancel", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Bench.yellow) }
            }
        }
    }
}

/** SwiftUI's alert with one text field: a title, a message, the field and two buttons. */
@Composable
fun FieldAlert(
    title: String,
    message: String,
    placeholder: String,
    value: String,
    onValue: (String) -> Unit,
    confirm: String,
    destructive: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val dark = LocalDark.current
    val panel = if (dark) Color(0.17f, 0.17f, 0.18f) else Color(0.97f, 0.97f, 0.97f)
    val c = bench()
    Dialog(onDismissRequest = onCancel) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(panel)) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = c.ink, textAlign = TextAlign.Center)
                Text(message, fontSize = 13.sp, color = c.ink, textAlign = TextAlign.Center)
                BenchTextField(
                    value, onValue, Modifier.fillMaxWidth().border(1.dp, c.hairline, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp),
                    placeholder = placeholder, capitalization = KeyboardCapitalization.Characters, fontSize = 15,
                )
            }
            Hairline()
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(Modifier.weight(1f).heightIn(min = 44.dp).clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = onCancel), contentAlignment = Alignment.Center) {
                    Text("Cancel", fontSize = 17.sp, color = Bench.yellow)
                }
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(c.hairline))
                Box(Modifier.weight(1f).heightIn(min = 44.dp).clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = onConfirm), contentAlignment = Alignment.Center) {
                    Text(confirm, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = if (destructive) Bench.bad else Bench.yellow)
                }
            }
        }
    }
}

/**
 * A sheet (modal page) as SwiftUI's .sheet with a NavigationStack: a title row with an optional leading and trailing
 * button, then the content.  `leading` and `trailing` are (label, action) pairs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BenchSheet(
    title: String,
    onDismiss: () -> Unit,
    leading: Pair<String, () -> Unit>? = null,
    trailing: Pair<String, () -> Unit>? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val dark = LocalDark.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = groupPage(dark),
        contentColor = bench().ink,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (leading != null) Text(leading.first, fontSize = 17.sp, color = Bench.yellow, modifier = Modifier.clickable(onClick = leading.second))
            }
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = bench().ink)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (trailing != null) Text(trailing.first, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Bench.yellow, modifier = Modifier.clickable(onClick = trailing.second))
            }
        }
        content()
    }
}

/** An explanation with a yellow rule at its left (NoteText of LiveView.swift). */
@Composable
fun NoteText(text: String, modifier: Modifier = Modifier) {
    Row(modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(Bench.yellow))
        Text(text, fontSize = 13.sp, color = bench().dim)
    }
}

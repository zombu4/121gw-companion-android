// The frame of the app (ports Meter121App.swift): the floating tab bar with the five pages (Live, Scope, Log, Card,
// Meter), the "Your meter is offline" window, the header every page has (ConnectBar: page name, link state, Connect /
// Disconnect) and the meter chooser sheet (MeterPicker).

package io.github.zombu4.meter121.views

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.link.LinkState
import io.github.zombu4.meter121.model.MeterController
import io.github.zombu4.meter121.model.MeterMode
import kotlinx.coroutines.launch
import java.util.Locale

/** What the activity does for the pages: the permission flows, the share sheet, a file chooser, a web link. */
interface AppActions {
    /** Connect to the meter at `address` (null: the first one heard), after the Bluetooth permissions are granted. */
    fun connect(address: String?)

    /** Run `done` once the Bluetooth permissions are granted (asking first, with an explanation); not at all when refused. */
    fun ensureBluetooth(done: () -> Unit)

    /** Ask for the microphone (voice notes), with an explanation first; `done(true)` when it is granted. */
    fun requestMicrophone(done: (Boolean) -> Unit)

    /** Whether the microphone permission is granted now. */
    fun hasMicrophone(): Boolean

    /** The Android share sheet for a file inside the app's folders (recordings, reports). */
    fun share(file: java.io.File, mime: String)

    /** The system file chooser; `done` gets the file name and its bytes (null when cancelled or unreadable). */
    fun pickFile(done: (name: String, bytes: ByteArray?) -> Unit)

    /** Open a web page. */
    fun openUrl(url: String)
}

val LocalMeter = compositionLocalOf<MeterController> { error("no MeterController provided") }
val LocalActions = compositionLocalOf<AppActions> { error("no AppActions provided") }

/** The five pages with the symbols of the tab bar. */
private enum class Tab(val label: String, val icon: BenchIcon) {
    LIVE("Live", BenchIcon.Gauge), SCOPE("Scope", BenchIcon.Waveform), LOG("Log", BenchIcon.Record),
    CARD("Card", BenchIcon.SdCard), METER("Meter", BenchIcon.Cpu)
}

/** RootView: the page of the selected tab, the floating tab bar over it and the offline window over both. */
@Composable
fun RootView(meter: MeterController, actions: AppActions, overlay: @Composable () -> Unit = {}) {
    val dark = when (meter.prefs.theme) {
        io.github.zombu4.meter121.model.AppTheme.DARK -> true
        io.github.zombu4.meter121.model.AppTheme.LIGHT -> false
        io.github.zombu4.meter121.model.AppTheme.SYSTEM -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    // the system bars' icons follow the colour scheme of the app, not the phone's
    val view = LocalView.current
    SideEffect {
        val w = (view.context as? Activity)?.window
        if (w != null) {
            val ic = WindowCompat.getInsetsController(w, view)
            ic.isAppearanceLightStatusBars = !dark
            ic.isAppearanceLightNavigationBars = !dark
        }
    }
    BenchRoot(dark) {
        CompositionLocalProvider(LocalMeter provides meter, LocalActions provides actions) {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            Box(Modifier.fillMaxSize().background(bench().background)) {
                when (Tab.entries[tab]) {
                    Tab.LIVE -> LiveView()
                    Tab.SCOPE -> ScopeView()
                    Tab.LOG -> LogView()
                    Tab.CARD -> CardView()
                    Tab.METER -> MeterTab()
                }
                Box(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    TabBar(tab) { tab = it }
                }
                // a module step keeps the module off the air for a while: no offline window over its page then
                if (meter.offline && meter.prefs.offlineWindow && !meter.modulePage.busy) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { OfflineOverlay() }
                }
            }
            overlay()
        }
    }
}

/** The floating capsule with the five tabs; the selected one is yellow on a darker pill. */
@Composable
private fun TabBar(selected: Int, onSelect: (Int) -> Unit) {
    val c = bench()
    val bar = if (c.dark) Color(0.16f, 0.16f, 0.165f) else Color.White
    val pill = if (c.dark) Color(0.07f, 0.07f, 0.075f) else Color(0.92f, 0.92f, 0.93f)
    val shape = RoundedCornerShape(50)
    Row(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(shape)
            .background(bar)
            .border(BorderStroke(0.5.dp, if (c.dark) Color(1f, 1f, 1f, 0.14f) else Color(0f, 0f, 0f, 0.10f)), shape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((i, t) in Tab.entries.withIndex()) {
            val on = i == selected
            val tint = if (on) Bench.yellow else c.ink
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clip(RoundedCornerShape(50))
                    .background(if (on) pill else Color.Transparent)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSelect(i) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BenchIconView(t.icon, tint, size = 24.dp, cutout = if (on) pill else bar)
                Text(t.label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tint, maxLines = 1)
            }
        }
    }
}

/** The Meter tab: a navigation stack of the Meter page, the Meter settings, the Module page and the App settings. */
@Composable
private fun MeterTab() {
    var route by rememberSaveable { mutableStateOf("info") }
    val meter = LocalMeter.current
    // the Module page is for our module firmware only: left when a meter with another module is connected
    if (route == "module" && meter.connected && !moduleShown(meter)) route = "info"
    BackHandler(enabled = route != "info") { route = "info" }
    when (route) {
        "meterSettings" -> Column(Modifier.fillMaxSize().background(bench().background)) {
            NavBar("Back", null, onBack = { route = "info" })
            Box(Modifier.weight(1f)) { MeterSettingsView() }
        }
        "module" -> Column(Modifier.fillMaxSize().background(bench().background)) {
            NavBar("Back", null, onBack = { route = "info" })
            Box(Modifier.weight(1f)) { ModuleView() }
        }
        "appSettings" -> SettingsView(onBack = { route = "info" })
        else -> MeterInfoView(
            openMeterSettings = { route = "meterSettings" }, openAppSettings = { route = "appSettings" },
            openModule = { route = "module" },
        )
    }
}

/** The bar of a pushed page: a back button at the left (the status-bar area above it is painted as the page). */
@Composable
fun NavBar(back: String, title: String?, onBack: () -> Unit, background: Color = bench().background) {
    val c = bench()
    Column(Modifier.fillMaxWidth().background(background).windowInsetsPadding(WindowInsets.statusBars)) {
        Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onBack).padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.foundation.Canvas(Modifier.size(12.dp, 20.dp)) {
                    val p = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width, 0f); lineTo(0f, size.height / 2f); lineTo(size.width, size.height)
                    }
                    drawPath(p, Bench.yellow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.6f * density, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                }
                Spacer(Modifier.width(6.dp))
                Text(back, fontSize = 17.sp, color = Bench.yellow)
            }
            if (title != null) {
                Spacer(Modifier.weight(1f))
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = c.ink)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(60.dp))
            }
        }
    }
}

/** "Your meter is offline" after a minute without a connection (companion OFFLINE_AFTER). */
@Composable
fun OfflineOverlay() {
    val meter = LocalMeter.current
    val c = bench()
    val scope = rememberCoroutineScope()
    Column(
        Modifier
            .padding(24.dp)
            .fillMaxWidth()
            .background(c.panel)
            .border(BorderStroke(1.dp, c.hairline))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Caption("Meter offline")
        Text("Your meter is offline", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "No connection for a minute. Is the meter on, with Bluetooth on (long PEAK), and no other app connected to it? The app keeps looking.",
            fontSize = 16.sp, color = c.dim,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val actions = LocalActions.current
            BenchButton("Keep looking", onClick = { actions.connect(null) }, accent = true)
            BenchButton("Stop", onClick = { scope.launch { meter.disconnect() } })
        }
    }
}

/** The header of every page: the page name, the link state, connect / disconnect. */
@Composable
fun ConnectBar(title: String) {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val link = meter.link
    val c = bench()
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    @Suppress("UNUSED_VARIABLE") val refresh = meter.tick        // `stale` depends on the clock: redraw once a second

    val stateColor = when (link.state) {
        LinkState.CONNECTED -> if (meter.stale && !meter.desk) Bench.yellow.copy(alpha = 0.5f) else Bench.yellow
        LinkState.SCANNING, LinkState.CONNECTING -> c.dim
        LinkState.LOST -> Bench.bad
        LinkState.IDLE -> c.hairline
    }
    val stateText = when (link.state) {
        LinkState.CONNECTED -> {
            var t = link.deviceName ?: "121GW"
            meter.version?.let { t += " · $it" }
            if (meter.desk) t += " · page Ld"
            if (meter.mode == MeterMode.BOOTLOADER) t += " · update mode"
            t
        }
        LinkState.IDLE -> link.detail.ifEmpty { "not connected" }
        else -> link.detail.ifEmpty { link.state.rawValue }
    }

    Row(
        Modifier.fillMaxWidth().background(c.panel).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title.uppercase(Locale.ROOT), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(stateColor))
                Text(stateText, fontSize = 12.sp, color = c.dim, maxLines = 2)
            }
        }
        if (link.state == LinkState.IDLE) {
            Box {
                // a long press offers the meter chooser, as the context menu of the iPhone app
                BenchButton("Connect", onClick = { actions.connect(null) }, accent = true, onLongClick = { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Choose a meter…") }, onClick = { menu = false; actions.ensureBluetooth { picking = true } })
                }
            }
        } else {
            BenchButton(if (link.state == LinkState.CONNECTED) "Disconnect" else "Stop", onClick = { scope.launch { meter.disconnect() } })
        }
    }
    if (picking) MeterPicker(onDismiss = { picking = false })
}

/** The meters heard in the last search; one tap connects to it (and it is searched first next time). */
@Composable
fun MeterPicker(onDismiss: () -> Unit) {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val link = meter.link
    val c = bench()
    androidx.compose.runtime.LaunchedEffect(Unit) { link.browse() }
    BenchSheet("Choose a meter", onDismiss, leading = "Close" to onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            FormSection("Meters heard") {
                if (link.found.isEmpty()) {
                    Text(
                        if (link.browsing) "Searching…" else "No meter heard. Is it on, with Bluetooth on (long PEAK)?",
                        color = c.dim, modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                for ((i, m) in link.found.withIndex()) {
                    if (i > 0) Hairline()
                    Row(
                        Modifier.fillMaxWidth().clickable { actions.connect(m.id); onDismiss() }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(m.name)
                        Spacer(Modifier.weight(1f))
                        Text("${m.rssi} dBm", color = c.dim, style = Tabular)
                    }
                }
                Hairline()
                Text(
                    "Search again",
                    color = Bench.yellow,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !link.browsing) { link.browse() }.padding(vertical = 8.dp),
                )
            }
            FormSection(null) {
                Text(
                    "Any meter (the first one heard)",
                    color = Bench.yellow,
                    modifier = Modifier.fillMaxWidth().clickable {
                        meter.prefs = meter.prefs.copy(meter = null)
                        actions.connect(null)
                        onDismiss()
                    }.padding(vertical = 8.dp),
                )
            }
        }
    }
}

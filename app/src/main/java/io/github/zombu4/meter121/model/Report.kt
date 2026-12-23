// The diagnosis report (Meter page, "Make report"; ports Model/Report.swift): one text file with what the app knows
// about the meter and the link and, in section [bluetooth diagnosis], about the phone's Bluetooth, to attach to a GitHub
// issue (companion report.py).  Anonymised over the whole text at the end: no Bluetooth address, no file path, no device
// name, no UUID (except the GATT table of the Bluetooth diagnosis).

package io.github.zombu4.meter121.model

import android.os.Build
import android.provider.Settings
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.kit.Frames
import io.github.zombu4.meter121.link.LinkStatistics
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val XDIAG_STATUS_FIRST = 40
private const val MCLOCK_STATUS_FIRST = 49

private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault())
private val FILE_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).withZone(ZoneId.systemDefault())

/**
 * The meter's nine link counters and its clock measurement (setting "Extended diagnosis", F-1.15 / F-1.17 on): on page
 * Ld the STATUS values, else the key codes 0x95 / 0x96.
 */
suspend fun MeterController.xdiagCollect(): List<String> {
    if (!prefs.extendedDiagnosis) return listOf("  off (App settings: Extended diagnosis)")
    if (!connected) return listOf("  not connected to a meter")
    if (!has(Feature.EXTENDED_DIAGNOSIS)) return listOf("  not supported by this firmware (${version ?: "?"}; F-1.15 or newer needed)")
    val out = ArrayList<String>()
    try {
        val (values, clock) = ops("diagnosis report", needDesk = false, wait = 2.5) { s ->
            if (desk) {
                val v = (0 until 9).map { s.statusValue(XDIAG_STATUS_FIRST + it) }
                var c: Frames.ClockMeasurement? = null
                if (has(Feature.CLOCK_MEASUREMENT)) {
                    val m = (0 until 7).map { s.statusValue(MCLOCK_STATUS_FIRST + it) }
                    c = Frames.mclockFromStatus(m)
                }
                Pair(v, c)
            } else {
                xdiagFrame = null
                if (!keyWithEcho(0x95)) throw OpsError("no echo of the counters request")
                waitFor(MeterController.XDIAG_WAIT) { xdiagFrame != null }
                val f = xdiagFrame ?: throw OpsError("the meter sent no counters (is the diagnosis on? it is switched on at connection)")
                var c: Frames.ClockMeasurement? = null
                if (has(Feature.CLOCK_MEASUREMENT)) {
                    mclockFrame = null
                    if (keyWithEcho(0x96)) {
                        waitFor(MeterController.XDIAG_WAIT) { mclockFrame != null }
                        c = mclockFrame?.let { Frames.mclockValues(it) }
                    }
                }
                Pair(Frames.xdiagValues(f), c)
            }
        }
        for ((n, v) in Frames.xdiagNames.zip(values)) out.add("  " + n.padEnd(44).take(44) + " $v")
        if (clock != null) {
            out.add("[meter clock]")
            out.addAll(Frames.mclockLines(clock))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        out.add("  error: ${e.message}")
    }
    return out
}

suspend fun MeterController.buildReport(): String {
    fun t(d: Instant): String = STAMP.format(d)
    fun row(k: String, v: String): String = "  " + k.padEnd(26).take(26) + " " + v
    fun ms(x: Double?): String = x?.let { String.format(Locale.US, "%.0f ms", it * 1000) } ?: "—"
    val l = ArrayList<String>()
    l.add("121GW Android app diagnosis report, ${t(Instant.now())}")
    l.add("")
    l.add("[app]")
    l.add(row("version", AppInfo.version))
    l.add(row("system", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MODEL}"))
    l.add("[meter]")
    l.add(row("firmware", version ?: fwKind.rawValue))
    l.add(row("bootloader", bootloader ?: "not reported"))
    l.add(row("mode", mode.rawValue + if (desk) ", page Ld" else ""))
    reading?.let { l.add(row("last reading", "${it.modeName} ${it.text} ${it.unit}, raw ${Frames.hexSpaced(it.raw)}")) }
    l.add("[link]")
    l.add(row("state", link.state.rawValue + if (link.detail.isEmpty()) "" else ": ${link.detail}"))
    l.add(row("bytes received", "${link.rxBytes}, ${link.reassembler.dropped} skipped as damaged"))
    val st = link.stats
    l.add(row("notifications", "${st.notifications}; sizes 1-20: ${st.sizes[0]}, 21-64: ${st.sizes[1]}, 65-244: ${st.sizes[2]}, larger: ${st.sizes[3]}"))
    l.add(row("gaps", "median ${ms(LinkStatistics.percentile(st.gaps, 0.5))}, 95 % ${ms(LinkStatistics.percentile(st.gaps, 0.95))}, max ${ms(st.gaps.maxOrNull())}"))
    l.add(row("writes", "${st.writes}, ${st.writeErrors} failed; confirmed after median ${ms(LinkStatistics.percentile(st.writeTimes, 0.5))}, max ${ms(st.writeTimes.maxOrNull())}"))
    l.add(row("signal at discovery", st.rssi.takeLast(5).joinToString(", ") { "#${it.connection}: ${it.dbm?.let { d -> "$d dBm" } ?: "?"}" }))
    l.add(row("MTU", (st.mtu?.toString() ?: "unknown") + if (st.mtuSource.isEmpty()) "" else " (${st.mtuSource})"))
    l.add(row("Bluetooth module", link.module?.text(link.stats.moduleVersion) ?: "not known"))
    l.add(row("status frames", "$statusFrames" + (framesPerSecond?.let { String.format(Locale.US, ", %.1f / s", it) } ?: "")))
    l.add(row("link 2", if (l2c.on) "on, pace ${MeterController.PACE_TICKS[l2c.pace]} ticks; ${link.link2.stats}" else "off"))
    l.add(row("heartbeat", "${hb.sent} sent, ${hb.probes} checks, ${hb.dead} dead links"))
    l.add(row("disconnects", "${st.disconnectCount}"))
    for (d in st.disconnects.takeLast(10)) l.add("    ${t(d.time)} ${if (d.byUser) "by the user" else d.why}")
    val pieces = link.damaged()
    if (pieces.isNotEmpty()) {
        l.add("  damaged pieces (length: first bytes):")
        for ((n, b) in pieces) l.add("    $n: ${Frames.hexSpaced(b)}")
    }
    // the Bluetooth diagnosis keeps the service and characteristic UUIDs (they name the module's GATT table, not a person)
    val diagFrom = l.size
    l.add("[bluetooth diagnosis]")
    l.addAll(link.diagnosisLines())
    val diagTo = l.size
    l.add("[meter link counters]")
    l.addAll(xdiagCollect())
    l.add("[update]")
    l.add(row("state", update.phase.rawValue + if (update.message.isEmpty()) "" else ": ${update.message}"))
    l.add(row("last transfer", update.lastTransfer.ifEmpty { "—" }))
    l.add("[transfer diagnosis]")
    l.add(if (diag.text.isEmpty()) "  not read" else "  " + diag.text)
    if (diag.values.isNotEmpty()) l.add("  STATUS: " + diag.values.joinToString(" "))
    l.add("[meter settings as last read]")
    if (settings.items.isEmpty()) l.add("  not read")
    for (i in settings.items) l.add(row(i.tag, "${i.text}  (${i.name})"))
    l.add("[app settings]")
    l.add(row("CSV format", prefs.csvFormat))
    l.add(row("clock on connect", if (prefs.clockOnConnect) "on" else "off"))
    l.add(row("update check", prefs.updateCheck.name.lowercase(Locale.ROOT)))
    l.add(row("extended diagnosis", if (prefs.extendedDiagnosis) "on" else "off"))
    l.add("[events]")
    for (e in events) l.add("  ${t(e.t)} ${e.text}")
    fun text(from: Int, to: Int): String = l.subList(from, to).joinToString("\n") + "\n"
    return anonymise(text(0, diagFrom)) + anonymise(text(diagFrom, diagTo), keepUuids = true) + anonymise(text(diagTo, l.size))
}

/**
 * The text with Bluetooth addresses, UUIDs, file paths and the phone's name replaced by placeholders; `keepUuids` leaves the
 * UUIDs (the GATT table of the Bluetooth diagnosis, which is the point of that section).
 */
fun MeterController.anonymise(text: String, keepUuids: Boolean = false): String {
    var s = text
    val patterns = listOf(
        "\\b[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\\b" to "<id>",
        "\\b[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}\\b" to "<address>",
        "\\b[0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5}\\b" to "<address>",
        "(?:file://)?/(?:var|private|Users|tmp|data|storage|sdcard|mnt)/[^\\s,;]*" to "<path>",
    )
    for ((p, r) in patterns) if (!(keepUuids && r == "<id>")) s = s.replace(Regex(p), r)
    val name = try {
        Settings.Global.getString(app.contentResolver, "device_name")
    } catch (_: Exception) {
        null
    }
    if (name != null && name.length >= 3) s = s.replace(name, "<device>")
    return s
}

/** The report written to a file in the cache folder, for the share sheet; null (and an event) when it could not be written. */
suspend fun MeterController.saveReport(): File? {
    val text = buildReport()
    val dir = File(app.cacheDir, "reports")
    return try {
        dir.mkdirs()
        val u = File(dir, "121GW_report_${FILE_STAMP.format(Instant.now())}.txt")
        u.writeBytes(text.toByteArray(Charsets.UTF_8))
        u
    } catch (e: java.io.IOException) {
        event("report: ${e.message}")
        null
    }
}

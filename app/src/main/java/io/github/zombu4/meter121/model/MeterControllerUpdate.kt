// Firmware and bootloader updates (ports Model/MeterController+Update.swift; companion app.py _check_release,
// _run_update, _update_firmware, _update_bootloader; FEATURES.md 2.10, 2.10a, 2.11 stage 4).
//
// With the two-part bootloader the meter restarts into its update mode (key code 0x91) and receives the file over
// Bluetooth, then restarts into it.  With EEVblog's bootloader the firmware goes to the SD card on the page Ld-bt and
// the key sequence installs it; the first install of the two-part bootloader also goes through Ld-bt (F-1.03 on).
// The release list and the files come from GitHub over HTTPS (java.net.HttpURLConnection on the IO dispatcher).

package io.github.zombu4.meter121.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.kit.Frames
import io.github.zombu4.meter121.kit.InstallPlan
import io.github.zombu4.meter121.kit.MeterFacts
import io.github.zombu4.meter121.kit.Releases
import io.github.zombu4.meter121.kit.SHA256
import io.github.zombu4.meter121.kit.Sender
import io.github.zombu4.meter121.kit.Transfer
import io.github.zombu4.meter121.kit.TransferError
import io.github.zombu4.meter121.kit.Version
import io.github.zombu4.meter121.kit.ZipReader
import io.github.zombu4.meter121.kit.timeIntervalSince
import io.github.zombu4.meter121.service.MeterService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

enum class UpdatePhase(val rawValue: String) {
    NONE("none"), AVAILABLE("available"), DOWNLOADING("downloading"), WAITING_LD("waiting_ld"), RESTARTING("restarting"),
    SENDING("sending"), DONE("done"), ERROR("error"),
}

/** A newer version of this app: its text and the page of the release. */
data class AppRelease(val text: String, val url: String)

/** The update page's state: what is offered, the running step and its progress. */
class UpdateState {
    var phase by mutableStateOf(UpdatePhase.NONE)
    var firmware by mutableStateOf<Releases.Entry?>(null)           // a newer firmware than the meter has
    var bootloader by mutableStateOf<Releases.Entry?>(null)         // a newer (or first) bootloader
    var latest by mutableStateOf<Map<Releases.Kind, List<Releases.Entry>>>(emptyMap())
    var checked by mutableStateOf<Instant?>(null)
    var checkError by mutableStateOf("")
    var what by mutableStateOf("")                                  // "firmware" / "bootloader" of the running step
    var step by mutableStateOf("")                                  // label of the running step
    var done by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
    var message by mutableStateOf("")
    var later by mutableStateOf(false)
    var lastTransfer by mutableStateOf("")
    var appNewer by mutableStateOf<AppRelease?>(null)
    val active: Boolean
        get() = phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.WAITING_LD || phase == UpdatePhase.RESTARTING || phase == UpdatePhase.SENDING
}

/** A chosen release or a checked file of the user's own. */
class InstallPick(
    val kind: Releases.Kind,
    val text: String,
    val tag: String?,
    val data: ByteArray?,
    val expect: String?,                    // the version the meter reports afterwards (null: a file of the user's own)
)

/** This app's releases, for the notice "a newer version of this app exists" (the Android app has its own repository). */
private const val APP_RELEASE_API = "https://api.github.com/repos/zombu4/121gw-companion-android/releases/latest"
private const val APP_RELEASE_PAGE = "https://github.com/zombu4/121gw-companion-android/releases/tag/"

val MeterController.meterFacts: MeterFacts
    get() = MeterFacts(connected, versionNumber, bootloader, mode == MeterMode.BOOTLOADER)

// MARK: HTTP

private data class HttpAnswer(val status: Int, val body: ByteArray)

private suspend fun httpGet(url: String, headers: Map<String, String> = emptyMap()): HttpAnswer = withContext(Dispatchers.IO) {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        for ((k, v) in headers) c.setRequestProperty(k, v)
        val status = c.responseCode
        val body = (if (status in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        HttpAnswer(status, body)
    } finally {
        c.disconnect()
    }
}

// MARK: release check

suspend fun MeterController.fetchReleases(): Map<Releases.Kind, List<Releases.Entry>> {
    val all = JSONArray()
    for (page in 1..5) {
        val a = httpGet(Releases.api + "&page=$page", mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "121GW-Android"))
        val part = try {
            if (a.status == 200) JSONArray(String(a.body, Charsets.UTF_8)) else null
        } catch (_: org.json.JSONException) {
            null
        } ?: throw TransferError("the release list could not be read")
        for (i in 0 until part.length()) all.put(part.get(i))
        if (part.length() < 100) break
    }
    return Releases.parse(all.toString().toByteArray(Charsets.UTF_8))
}

/** "1.2" or "v1.2.0" as three numbers; null when it is not one. */
private fun appVersion(text: String): Version? {
    val parts = text.removePrefix("v").split(".")
    if (parts.isEmpty() || parts.size > 3) return null
    val n = parts.map { it.toIntOrNull() ?: return null }
    return Version(n[0], n.getOrElse(1) { 0 }, n.getOrElse(2) { 0 })
}

/** The newest release of this app when it is newer than the one running, else null (a failure is not an error). */
private suspend fun newerApp(): AppRelease? {
    val a = httpGet(APP_RELEASE_API, mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "121GW-Android"))
    if (a.status != 200) return null
    val tag = try {
        org.json.JSONObject(String(a.body, Charsets.UTF_8)).optString("tag_name")
    } catch (_: org.json.JSONException) {
        return null
    }
    val theirs = appVersion(tag) ?: return null
    val mine = appVersion(AppInfo.version) ?: return null
    return if (theirs > mine) AppRelease(tag.removePrefix("v"), APP_RELEASE_PAGE + tag) else null
}

/**
 * Offer what is newer than the meter has (a meter in update mode is offered the newest firmware; a meter with EEVblog's
 * bootloader the two-part bootloader).
 */
suspend fun MeterController.checkRelease(force: Boolean = false) {
    if (update.active) return
    if (prefs.updateCheck == UpdateCheck.NEVER && !force) {
        update.checkError = "update check off (App settings)"
        return
    }
    val c = update.checked
    if (prefs.updateCheck == UpdateCheck.DAILY && !force && c != null && Instant.now().timeIntervalSince(c) < 86_400) return
    try {
        val r = fetchReleases()
        update.latest = r
        var fw: Releases.Entry? = null
        var bl: Releases.Entry? = null
        val newest = r[Releases.Kind.FIRMWARE]?.firstOrNull()
        if (newest != null && (mode == MeterMode.BOOTLOADER || (versionNumber?.let { newest.version > it } ?: false))) fw = newest
        val newestBl = r[Releases.Kind.BOOTLOADER]?.firstOrNull()
        if (newestBl != null) {
            val have = Version.fromMeterText(bootloader, prefix = 'B')
            if (have != null && newestBl.version > have) bl = newestBl
            if (bootloader == "EEV") bl = newestBl
        }
        update.appNewer = try {
            newerApp()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        update.firmware = fw
        update.bootloader = bl
        update.checked = Instant.now()
        update.checkError = ""
        if (update.phase == UpdatePhase.NONE || update.phase == UpdatePhase.AVAILABLE) {
            update.phase = if (fw != null || bl != null) UpdatePhase.AVAILABLE else UpdatePhase.NONE
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        update.checkError = "releases: ${e.message}"
    }
}

// MARK: downloads (kept in the cache folder, so a second meter needs no download)

private fun MeterController.cache(): File = File(app.cacheDir, "releases")

private suspend fun zipChecked(tag: String, zname: String): ZipReader {
    val r1 = httpGet(Releases.asset(tag, zname).toString())
    val r2 = httpGet(Releases.asset(tag, "$zname.sha256").toString())
    if (r1.status != 200 || r2.status != 200) throw TransferError("$zname could not be downloaded")
    val want = String(r2.body, Charsets.UTF_8).trim().split(" ").firstOrNull()?.lowercase() ?: ""
    val got = SHA256.hex(r1.body)
    if (got != want.trim()) throw TransferError("$zname: SHA-256 $got does not match the published $want")
    return ZipReader(r1.body, Zip::inflate)
}

suspend fun MeterController.firmwareImage(tag: String): ByteArray {
    val path = File(File(cache(), tag), "EEVBlog.bin")
    val cached = try { if (path.isFile) path.readBytes() else null } catch (_: java.io.IOException) { null }
    if (cached != null && Releases.checkImage(cached) == null) return cached
    val zname = "firmware-$tag.zip"
    val z = zipChecked(tag, zname)
    if (!z.names.contains("2_fast/EEVBlog.bin")) throw TransferError("$zname has no 2_fast/EEVBlog.bin")
    val data = z.read("2_fast/EEVBlog.bin")
    Releases.checkImage(data)?.let { throw TransferError("$zname: not a 121GW application image: $it") }
    path.parentFile?.mkdirs()
    writeAtomic(path, data)
    return data
}

/** Writes through a temp file in the same folder and renames it over the target (Swift: .atomic), so a killed app never leaves half a cache file. */
private fun writeAtomic(target: File, data: ByteArray) {
    val tmp = File(target.parentFile, target.name + ".tmp")
    try {
        java.io.FileOutputStream(tmp).use { out ->
            out.write(data)
            out.fd.sync()
        }
        java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    } finally {
        tmp.delete()                                              // only still there when the write or the move failed
    }
}

/** The two files of a bootloader release: install.bin (the first install through the SD card) and blimage.bin. */
class BootloaderFiles(val install: ByteArray, val image: ByteArray)

suspend fun MeterController.bootloaderFiles(tag: String): BootloaderFiles {
    val folder = File(cache(), tag)
    val pi = File(folder, "install.bin")
    val pb = File(folder, "blimage.bin")
    val i0 = try { if (pi.isFile) pi.readBytes() else null } catch (_: java.io.IOException) { null }
    val b0 = try { if (pb.isFile) pb.readBytes() else null } catch (_: java.io.IOException) { null }
    // accepted only when install.bin is valid and blimage.bin is the bootloader inside it (install.bin[0x500...]), as the download below derives it
    if (i0 != null && b0 != null && Releases.checkInstall(i0) == null && b0.isNotEmpty() &&
        i0.size >= 0x500 + b0.size && i0.copyOfRange(0x500, 0x500 + b0.size).contentEquals(b0)) return BootloaderFiles(i0, b0)
    val zname = "bootloader-$tag.zip"
    val z = zipChecked(tag, zname)
    if (!z.names.contains("install.bin") || !z.names.contains("blimage.bin")) throw TransferError("$zname lacks install.bin or blimage.bin")
    val inst = z.read("install.bin")
    val boot = z.read("blimage.bin")
    Releases.checkInstall(inst)?.let { throw TransferError("$zname: $it") }
    if (inst.size < 0x500 + boot.size || !inst.copyOfRange(0x500, 0x500 + boot.size).contentEquals(boot)) {
        throw TransferError("$zname: install.bin and blimage.bin hold different bootloaders")
    }
    folder.mkdirs()
    writeAtomic(pi, inst)
    writeAtomic(pb, boot)
    return BootloaderFiles(inst, boot)
}

// MARK: running an update

/** what: "firmware", "bootloader" or "both" of the newest releases, or the picks of the user (METER view). */
fun MeterController.runUpdate(what: String, picks: Map<Releases.Kind, InstallPick> = emptyMap()) {
    if (update.active || updateActive) return                      // one update at a time, also after a quick double tap
    updateCancelled = false
    updateActive = true
    update.phase = UpdatePhase.DOWNLOADING
    update.message = ""
    MeterService.userAction()
    syncService()
    scopeLaunch {
        event("update $what started" + if (picks.isEmpty()) "" else " (chosen by the user)")
        try {
            val steps = if (what == "both") mutableListOf("firmware", "bootloader") else mutableListOf(what)
            if (what == "both" && bootloader != "EEV") steps.reverse()      // two-part: the bootloader first
            for (s in steps) {
                if (s == "firmware") updateFirmware(picks[Releases.Kind.FIRMWARE]) else updateBootloader(picks[Releases.Kind.BOOTLOADER])
            }
            update.phase = UpdatePhase.DONE
            update.step = ""
            event("update done")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            update.phase = UpdatePhase.ERROR
            update.message = e.message ?: "update failed"
            event("update stopped: ${e.message}")
        }
        updateActive = false
        updateSender = null
        syncService()
        if (update.phase == UpdatePhase.DONE) afterUpdate()
    }
}

fun MeterController.cancelUpdate() {
    updateCancelled = true
    updateSender?.cancelled = true
}

private suspend fun MeterController.updateFirmware(pick: InstallPick?) {
    val p: InstallPick = pick ?: run {
        val fw = update.firmware ?: return
        InstallPick(Releases.Kind.FIRMWARE, fw.text, fw.tag, null, fw.text)
    }
    update.phase = UpdatePhase.DOWNLOADING
    update.what = "firmware"
    update.step = p.text
    update.message = if (p.data == null) "getting ${p.text} from the releases" else "checking ${p.text}"
    val data = p.data ?: firmwareImage(p.tag!!)
    if (mode == MeterMode.BOOTLOADER || Version.fromMeterText(bootloader, prefix = 'B') != null) {
        if (data.size > Releases.blFirmwareMax) {
            throw TransferError("${p.text} has ${data.size} bytes; the two-part bootloader takes firmware images of at most ${Releases.blFirmwareMax} bytes")
        }
        enterUpdateMode()
        bootSend(data, Transfer.kindFirmware, null, p.text)
        val expect = p.expect
        waitRestart({ mode == MeterMode.FIRMWARE && (expect == null || version == expect) },
            failure = "the meter did not come back with ${p.text}", what = "it starts ${p.text}")
        update.message = ""
    } else {
        val s = Sender { link.send(it) }
        updateSender = s
        waitLd(s)
        val deflate: ((ByteArray) -> ByteArray?)? = if (has(Feature.PACKED)) Zip::deflate else null
        sendTracked(s, p.text, data.size) { s.run(data, deflate = deflate) }
        update.message = "${p.text} is on the SD card. To install: switch the meter off, hold HOLD and MEM while switching it on, then press SETUP."
    }
}

private suspend fun MeterController.updateBootloader(pick: InstallPick?) {
    val p: InstallPick = pick ?: run {
        val bl = update.bootloader ?: return
        InstallPick(Releases.Kind.BOOTLOADER, bl.text, bl.tag, null, bl.text)
    }
    update.phase = UpdatePhase.DOWNLOADING
    update.what = "bootloader"
    update.step = p.text
    update.message = if (p.data == null) "getting ${p.text} from the releases" else "checking ${p.text}"
    var first: ByteArray? = null
    val boot: ByteArray
    if (p.data != null) {
        boot = p.data
    } else {
        val files = bootloaderFiles(p.tag!!)
        first = files.install
        boot = files.image
    }
    if (bootloader == "EEV") {
        val inst = first ?: throw TransferError("a bootloader file of your own is not sent to EEVblog's bootloader")
        val v = versionNumber
        if (v == null || v < Version(1, 0, 3)) {
            throw TransferError("the first bootloader install needs firmware F-1.03 or newer on the meter: update the firmware first")
        }
        val s = Sender { link.send(it) }
        updateSender = s
        waitLd(s)
        val deflate: ((ByteArray) -> ByteArray?)? = if (has(Feature.PACKED)) Zip::deflate else null
        try {
            sendTracked(s, p.text, inst.size) { s.run(inst, Transfer.kindInstall, deflate) }
        } catch (e: TransferError) {
            // F-1.03 as first built could restart before its END answer: the meter's own report decides
            if (!e.reason.contains("no answer to packet")) throw e
        }
    } else {
        enterUpdateMode()
        val ver = if (p.expect != null) Version.fromMeterText(p.text, prefix = 'B') else null
        bootSend(boot, Transfer.kindBootloader, ver?.let { (it.a shl 16) or (it.b shl 8) or it.c }, p.text)
    }
    val expect = p.expect
    waitRestart({ if (expect != null) bootloader == expect else mode == MeterMode.FIRMWARE },
        failure = if (expect != null) "the meter did not report bootloader ${p.text}" else "the meter did not restart into its firmware",
        what = "it starts bootloader ${p.text}")
    update.message = ""
}

private suspend fun MeterController.waitLd(s: Sender) {
    update.phase = UpdatePhase.WAITING_LD
    update.message = ""
    while (true) {
        if (updateCancelled) throw TransferError("cancelled")
        if (s.probe()) return
        sleep(1.0)
    }
}

/** Restart the meter into the bootloader's update mode (key code 0x91) unless it is there already. */
private suspend fun MeterController.enterUpdateMode() {
    if (mode == MeterMode.BOOTLOADER) return
    stopLink2()
    try {
        link.send(Frames.updateModeRequest)                        // the confirmation can be lost with the link
    } catch (_: Exception) {
        // the meter restarts: the answer may never come
    }
    link.quickRetryWanted = true                                   // the bootloader waits only 30 s for the first packet
    try {
        waitRestart({ mode == MeterMode.BOOTLOADER }, failure = "the meter did not come back in its update mode",
            what = "into its update mode", poll = { probeKeptLink() })
    } finally {
        link.quickRetryWanted = false
    }
}

/** The old BLE112 module keeps its connection through the meter's reset: ask the bootloader on the same link. */
private suspend fun MeterController.probeKeptLink() {
    val s = Sender { link.send(it) }
    updateSender = s
    try {
        val v = try { s.bootVersion() } catch (_: Exception) { null }
        if (v != null) {
            event("update-mode probe on the kept link: bootloader $v")
            setBootloaderMode(v)
        }
    } finally {
        updateSender = null
    }
}

/**
 * The meter restarts: wait for the link to drop and come back (the link reconnects by itself), then for ready().  After
 * an update over a link that survived the restarts the version is asked on the same connection.
 */
private suspend fun MeterController.waitRestart(
    ready: () -> Boolean, failure: String, what: String, timeout: Double = 90.0, poll: (suspend () -> Unit)? = null,
) {
    update.phase = UpdatePhase.RESTARTING
    update.message = what
    val end = Instant.now().plusMillis((timeout * 1000).toLong())
    var nextPoll = Instant.now().plusMillis((MeterController.RESTART_POLL * 1000).toLong())
    val pollKept: suspend () -> Unit = poll ?: { askVersionOnce() }
    while (Instant.now().isBefore(end) && connected && !ready()) {
        if (!Instant.now().isBefore(nextPoll)) {
            pollKept()
            nextPoll = Instant.now().plusMillis((MeterController.RESTART_POLL * 1000).toLong())
        }
        sleep(0.2)
    }
    while (Instant.now().isBefore(end) && !ready()) {
        if (updateCancelled) throw TransferError("cancelled")
        sleep(0.2)
    }
    if (!ready()) throw TransferError(failure)
}

private suspend fun MeterController.bootSend(data: ByteArray, kind: Int, version: Int?, text: String) {
    val s = Sender { link.send(it) }
    updateSender = s
    val packed = Version.fromMeterText(bootloader, prefix = 'B')?.let { it >= Version.packedBootloader } ?: false
    val deflate: ((ByteArray) -> ByteArray?)? = if (packed) Zip::deflate else null
    sendTracked(s, text, data.size) { s.runBoot(data, kind, version, deflate) }
}

private suspend fun MeterController.sendTracked(s: Sender, text: String, total: Int, job: suspend () -> Unit) {
    update.phase = UpdatePhase.SENDING
    update.done = 0
    update.total = total
    update.step = text
    val dropped0 = link.reassembler.dropped
    val progress: Job = scopeLaunch {
        while (true) {
            update.done = s.done
            update.total = if (s.total > 0) s.total else total
            delay(200)
        }
    }
    var failure: Exception? = null
    try {
        job()
    } catch (e: CancellationException) {
        progress.cancel()
        throw e
    } catch (e: Exception) {
        failure = e
    }
    progress.cancel()
    val dropped = maxOf(0, link.reassembler.dropped - dropped0)
    update.lastTransfer = "$text: " + s.stats.text(dropped)
    event("transfer of ${update.lastTransfer}")
    if (failure != null) throw failure
    update.done = s.total
}

private suspend fun MeterController.afterUpdate() {
    if (connected && mode == MeterMode.FIRMWARE) checkRelease(force = true)
}

// MARK: a chosen version or a file of the user's own

/** A file of the user's own, checked as the meter checks a release image; the pick, or the reason for the refusal. */
fun MeterController.stageFile(name: String, data: ByteArray): Pair<InstallPick?, String?> {
    if (Releases.checkImage(data) == null) return InstallPick(Releases.Kind.FIRMWARE, name, null, data, null) to null
    if (Releases.checkBootloaderImage(data) == null) return InstallPick(Releases.Kind.BOOTLOADER, name, null, data, null) to null
    return null to "not a firmware image (${Releases.checkImage(data)}) and not a two-part bootloader image (${Releases.checkBootloaderImage(data)})"
}

fun MeterController.plan(pick: InstallPick): InstallPlan {
    if (pick.data != null) {
        return InstallPlan.make(kind = pick.kind, meter = meterFacts, customName = pick.text, customSize = pick.data.size)
    }
    val entry = update.latest[pick.kind]?.firstOrNull { it.tag == pick.tag }
    return InstallPlan.make(kind = pick.kind, meter = meterFacts, release = entry, newest = update.latest[pick.kind]?.firstOrNull()?.version)
}

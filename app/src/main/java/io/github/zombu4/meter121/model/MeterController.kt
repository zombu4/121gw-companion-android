// The app's model of the connected meter (ports Model/MeterController.swift, companion app.py, class Companion): what runs
// on the meter, the readings, page Ld (desk mode), the heartbeat, link 2 and its pace, remote keys, time sync and
// recording.  All on the main thread; background loops are coroutines that look once a second, as the companion's
// threads do.  Every observable field is Compose state, so a page that reads it redraws when it changes.
//
// The page Ld operations (card, settings, diagnosis) are in MeterControllerDesk.kt, the steps of the Module page in
// MeterControllerModule.kt, the firmware and bootloader updates in MeterControllerUpdate.kt and the diagnosis report in Report.kt, as extensions of this class.

package io.github.zombu4.meter121.model

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue
import io.github.zombu4.meter121.kit.AnswerQueue
import io.github.zombu4.meter121.kit.CardClient
import io.github.zombu4.meter121.kit.CardProtocol
import io.github.zombu4.meter121.kit.Derived
import io.github.zombu4.meter121.kit.DerivedValues
import io.github.zombu4.meter121.kit.Display
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.kit.Frame
import io.github.zombu4.meter121.kit.FrameKind
import io.github.zombu4.meter121.kit.Frames
import io.github.zombu4.meter121.kit.Link2Block
import io.github.zombu4.meter121.kit.LogTrigger
import io.github.zombu4.meter121.kit.LogTriggerMode
import io.github.zombu4.meter121.kit.MeterClock
import io.github.zombu4.meter121.kit.MeterKey
import io.github.zombu4.meter121.kit.MeterWhere
import io.github.zombu4.meter121.kit.Reading
import io.github.zombu4.meter121.kit.Sender
import io.github.zombu4.meter121.kit.Session
import io.github.zombu4.meter121.kit.Transfer
import io.github.zombu4.meter121.kit.TransferError
import io.github.zombu4.meter121.kit.Version
import io.github.zombu4.meter121.kit.addingTimeInterval
import io.github.zombu4.meter121.kit.BluetoothModule
import io.github.zombu4.meter121.kit.instantOfEpochSeconds
import io.github.zombu4.meter121.kit.timeIntervalSince
import io.github.zombu4.meter121.kit.timeIntervalSince1970
import io.github.zombu4.meter121.link.LinkState
import io.github.zombu4.meter121.link.MeterLink
import io.github.zombu4.meter121.link.NTPClient
import io.github.zombu4.meter121.link.VoiceNotes
import io.github.zombu4.meter121.service.MeterService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

enum class FirmwareKind(val rawValue: String) { UNKNOWN("unknown"), FAST("fast"), OTHER("other") }
enum class MeterMode(val rawValue: String) { UNKNOWN("unknown"), FIRMWARE("firmware"), BOOTLOADER("bootloader") }

/** One line of the event log of the Meter page. */
class LogEvent(val t: Instant, val text: String) {
    val id: Long = nextId++

    private companion object {
        var nextId = 0L
    }
}

/** The clock of the meter as last set, and the result of the clock on connect. */
class ClockStatus {
    var last by mutableStateOf<String?>(null)         // "YYYY-MM-DD HH:MM:SS" the meter was set to
    var offset by mutableStateOf<Double?>(null)
    var delay by mutableStateOf<Double?>(null)
    var auto by mutableStateOf("")                    // result of the clock on connect
}

/** The start of a pace window of link 2: the time and the counters then. */
data class PaceWindow(val time: Instant, val lost: Int, val blocks: Int, val statusFrames: Int)

/** Link 2 as the controller runs it: on or off, the pace (index into paceTicks), clean windows in a row. */
class Link2Control {
    var on by mutableStateOf(false)
    var pace by mutableIntStateOf(MeterController.PACE_START)
    var clean = 0
    var window: PaceWindow? = null

    fun reset() {
        on = false
        pace = MeterController.PACE_START
        clean = 0
        window = null
    }
}

/** The heartbeat counters of the Link block of the Meter page. */
class HeartbeatCounters {
    var sent by mutableIntStateOf(0)
    var probes by mutableIntStateOf(0)
    var dead by mutableIntStateOf(0)
}

class OpsError(message: String) : Exception(message)

class MeterController(val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val link = MeterLink(app)

    private var prefsState by mutableStateOf(Preferences.load(app))
    var prefs: Preferences
        get() = prefsState
        set(v) {
            if (v != prefsState) {
                prefsState = v
                v.save(app)
            }
        }

    var session by mutableStateOf(Session(), neverEqualPolicy())
        private set
    var lastFrameAt by mutableStateOf<Instant?>(null)
        private set
    var fwKind by mutableStateOf(FirmwareKind.UNKNOWN)
        private set
    var version by mutableStateOf<String?>(null)
        private set
    var bootloader by mutableStateOf<String?>(null)
        private set
    var mode by mutableStateOf(MeterMode.UNKNOWN)
        private set
    var desk by mutableStateOf(false)
        private set
    var offline by mutableStateOf(false)
        private set
    val l2c = Link2Control()
    val clock = ClockStatus()
    val events = mutableStateListOf<LogEvent>()
    var recording by mutableStateOf(false)
        private set
    var recordingRows by mutableIntStateOf(0)
        private set
    var recordingFile by mutableStateOf<File?>(null)
        private set
    var recordingStart by mutableStateOf<Instant?>(null)
        private set
    var voiceListening by mutableStateOf(false)         // voice notes: the microphone is on for this recording
        private set
    var voiceHeard by mutableStateOf("")                // the words heard last
        private set
    var voiceStatus by mutableStateOf("")               // e.g. the one-time download of the speech model
        private set
    var voiceNotes by mutableIntStateOf(0)              // phrases written into this recording
        private set
    var recordingClosing by mutableStateOf(false)       // stopped: waiting for the last phrase before closing
        private set
    var statusFrames by mutableIntStateOf(0)
        private set
    var framesPerSecond by mutableStateOf<Double?>(null)
        private set
    var busyText by mutableStateOf("")                  // the operation that holds the link, for the UI
    val hb = HeartbeatCounters()
    var derived by mutableStateOf(DerivedValues())      // REL %, loop %, Pt, limit (Derived of the kit)
        private set
    val card = CardState()                              // the SD card page (MeterControllerDesk.kt)
    val settings = SettingsState()                      // the meter's SETUP settings
    var diag by mutableStateOf(DiagState())             // the transfer diagnosis
    var cardCancel: (() -> Unit)? = null
    val update = UpdateState()                          // firmware and bootloader updates (MeterControllerUpdate.kt)
    val modulePage = ModuleState()                      // our module firmware (MeterControllerModule.kt)
    var followSeen = false                              // FB 01 FA, the answer to key code 0xBD, came
    var updateSender: Sender? = null
    var updateCancelled = false
    var lastReleaseCheck: Instant = Instant.EPOCH

    /** Bumped once a second so a page that shows plain counters (link statistics) redraws. */
    var tick by mutableIntStateOf(0)
        private set

    private val recorder = Recorder(app)
    private val voice = VoiceNotes(app)

    // answers the waiting operations look for
    private var keyEcho: ByteArray? = null
    private var versionEcho: Instant? = null
    private var versionAnswer: String? = null
    private var blAnswer: String? = null
    private var clockEcho: ByteArray? = null
    var xdiagFrame: ByteArray? = null                   // the last F9 answer (extended diagnosis)
    var mclockFrame: ByteArray? = null                  // the last FA answer (clock measurement)
    private var derivedState = Derived()
    private var stFirst: Instant? = null
    private var opsBusy: String? = null                 // the exclusive use of the link by one operation
    var sender: Sender? = null                          // the page Ld sender of the running operation
        private set
    val extAnswers = AnswerQueue<ByteArray>()           // answers of type 0x82 (card and settings requests)
    private var askTask: Job? = null
    private val loops = ArrayList<Job>()
    private var aliveAt: Instant = Instant.EPOCH
    private var aliveBytes = -1
    private var lostSince: Instant? = null
    internal var hbQuiet = false                        // no heartbeat bytes
    var updateActive = false                            // a firmware or bootloader update owns the link (stage 3)
    private var serviceText = ""
    private var serviceMic = false

    init {
        link.onFrame = { f, t -> frame(f, t) }
        link.onState = { s, d -> linkState(s, d) }
        loops.add(every(1.0) { watchDesk() })
        loops.add(every(1.0) { heartbeatStep(Instant.now()); tick += 1; syncService() })
        loops.add(every(1.0) { paceStep(Instant.now()) })
        loops.add(every(60.0) { recheckReleases() })
    }

    /** Starts a coroutine of the controller (on the main thread); the page operations run in it. */
    fun scopeLaunch(block: suspend () -> Unit): Job = scope.launch { block() }

    private fun every(s: Double, f: suspend () -> Unit): Job = scope.launch {
        while (true) {
            delay((s * 1000).toLong())
            f()
        }
    }

    // MARK: derived state

    val reading: Reading? get() = session.last
    val connected: Boolean get() = link.state == LinkState.CONNECTED
    val versionNumber: Version? get() = if (fwKind == FirmwareKind.FAST) Version.fromMeterText(version) else null
    fun has(f: Feature): Boolean = versionNumber?.has(f) ?: false
    val stale: Boolean get() = lastFrameAt?.let { Instant.now().timeIntervalSince(it) > STALE_AFTER } ?: true

    /** The old BLE112 module (MTU 23) with firmware that knows careful mode (F-1.19 on). */
    val carefulWanted: Boolean get() = link.module == BluetoothModule.OLD && has(Feature.CAREFUL)
    val link2Supported: Boolean get() = carefulWanted && has(Feature.LINK2)

    val link2Note: String?
        get() {
            if (!connected || !carefulWanted || link2Supported) return null
            return "this meter's old Bluetooth module damages and loses readings; firmware F-1.31 or newer sends them " +
                "protected and faster (link 2): update the firmware"
        }

    /** Why no card, settings or diagnosis command can start now, or null. */
    val lockReason: String?
        get() {
            if (!connected) return "not connected to a meter"
            if (updateActive) return "a firmware or bootloader update is running"
            if (mode == MeterMode.BOOTLOADER) return "the meter is in its update mode"
            if (modulePage.busy) return "a module step is running: ${modulePage.op}"
            if (!desk && !has(Feature.METER_API)) return "show the SETUP page Ld on the meter first (Bluetooth on, logging off)"
            opsBusy?.let { return "the link is busy: $it" }
            return null
        }

    fun event(text: String) {
        events.add(LogEvent(Instant.now(), text))
        repeat(max(0, events.size - 300)) { events.removeAt(0) }
    }

    // MARK: connection

    fun connect(id: String? = null) {
        hbQuiet = false
        link.connect(id ?: prefs.meter)
        MeterService.userAction()                          // a refused foreground start may be tried again now
        syncService()
    }

    /**
     * Disconnect by the user: the heartbeat stops, the meter's watch is switched off with one 0xFD, then the link is
     * closed.
     */
    suspend fun disconnect() {
        hbQuiet = true
        if (connected) {
            var done = false
            scope.launch {
                try {
                    link.send(Frames.heartbeatOff)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e                                    // cancelled: not a dead link
                } catch (_: Exception) {
                    // a dead link: the disconnect goes on
                }
                done = true
            }
            waitFor(1.0) { done }                        // at most 1 s: a dead link must not hold up the disconnect
        }
        link.disconnect()
        syncService()
    }

    private fun linkState(s: LinkState, d: String) {
        event("link ${s.rawValue}" + (if (d.isEmpty()) "" else ": $d"))
        desk = false
        lastFrameAt = null
        l2c.reset()
        statusFrames = 0
        stFirst = null
        framesPerSecond = null
        if (s == LinkState.CONNECTED) {
            modulePage.connectionNew(link.deviceID)
            fwKind = FirmwareKind.UNKNOWN
            version = null
            mode = MeterMode.UNKNOWN
            link.deviceID?.let { prefs = prefs.copy(meter = it) }
            if (update.phase in listOf(UpdatePhase.NONE, UpdatePhase.AVAILABLE, UpdatePhase.DONE, UpdatePhase.ERROR)) {
                update.phase = UpdatePhase.NONE
                update.later = false
                update.message = ""
            }
            askTask?.cancel()
            askTask = scope.launch { askVersion() }
        }
        syncService()
    }

    /** Tells the foreground service what the process is doing: it runs while the link is wanted or a recording runs. */
    fun syncService() {
        // a module speed change stays away from the meter for a while: the process has to stay
        val wanted = link.want || recording || recordingClosing || updateActive || modulePage.busy
        val text = when {
            recording -> "Recording: $recordingRows readings" + if (link.state == LinkState.CONNECTED) "" else " (meter not connected)"
            link.state == LinkState.CONNECTED -> (link.deviceName ?: "121GW") + (version?.let { " · $it" } ?: "") + " connected"
            link.want -> link.detail.ifEmpty { link.state.rawValue }
            modulePage.busy -> "module ${modulePage.op} running"
            else -> "not connected"
        }
        if (wanted == MeterService.running && text == serviceText && voiceListening == serviceMic) return
        serviceText = text
        serviceMic = voiceListening
        MeterService.sync(app, wanted, text, voiceListening)
    }

    // MARK: frames

    private fun frame(f: Frame, t: Instant) {
        when (f.kind) {
            FrameKind.STATUS -> {
                val r = Display.decode(f.bytes, t)
                session.add(r)
                session = session                          // the session is changed in place: tell Compose
                derivedState.options = prefs.derived
                derivedState.feed(r)
                derived = derivedState.values()
                if (!recordingClosing) recorder.add(r, derived.verdict)     // the trigger needs the verdict
                if (recording) recordingRows = recorder.rows
                statusFrames += 1
                if (stFirst == null) stFirst = t
                stFirst?.let { s ->
                    if (statusFrames > 10) framesPerSecond = (statusFrames - 1).toDouble() / max(0.001, t.timeIntervalSince(s))
                }
                if (desk) event("page Ld left (status frames again)")
                lastFrameAt = t
                desk = false
            }
            FrameKind.VERSION -> versionAnswer = Frames.versionText(f.bytes)
            FrameKind.BL_VERSION -> blAnswer = Frames.blVersionText(f.bytes)
            FrameKind.XDIAG -> xdiagFrame = f.bytes
            FrameKind.MCLOCK -> mclockFrame = f.bytes
            FrameKind.KEY_ECHO -> {
                keyEcho = f.bytes
                if (f.bytes.contentEquals(Frames.versionRequest)) versionEcho = t
            }
            FrameKind.CLOCK_ECHO -> clockEcho = f.bytes
            FrameKind.FOLLOW -> followSeen = true
            FrameKind.BFT -> {
                if ((f.bytes[2].toInt() and 0xFF) == 0x82) {
                    extAnswers.put(f.bytes)
                } else {
                    Transfer.answer(f.bytes)?.let { a ->
                        sender?.answers?.put(a)
                        updateSender?.answers?.put(a)
                    }
                }
            }
        }
    }

    // MARK: what runs on the meter

    /**
     * After each connection: the firmware answers the version request with its echo and a version frame (then the
     * bootloader question); the bootloader's update mode answers only its own status request; nothing at all: the link
     * was not ready (page Ld shown or an SD access running): ask again later.
     */
    private suspend fun askVersion() {
        var echoOnly = 0
        var ldNoted = false
        while (connected && mode == MeterMode.UNKNOWN) {
            if (desk) {
                if (!ldNoted) {
                    event("page Ld shown: the version is asked when the meter leaves it")
                    ldNoted = true
                }
                sleep(1.0)
                continue
            }
            versionEcho = null
            versionAnswer = null
            blAnswer = null
            try {
                link.send(Frames.versionRequest)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                    // cancelled: not a dead link
            } catch (_: Exception) {
                break
            }
            waitFor(VERSION_WAIT) { versionAnswer != null }
            event("version question: " + (versionAnswer?.let { "answer $it" } ?: if (versionEcho != null) "echo only" else "no answer"))
            if (versionAnswer != null || versionEcho != null) {
                if (link.link2.locked) {
                    event("link 2 blocks from an earlier connection: decoded")
                } else {
                    link.link2Expected = false             // plain answers: no decoder in front (it holds bytes back)
                }
            }
            val v = versionAnswer
            if (v != null) {
                fwKind = FirmwareKind.FAST
                version = v
                bootloader = askBootloader()
                mode = MeterMode.FIRMWARE
                xdiagConnect()
                link2Connect()
                releaseCheckNow()
                if (prefs.clockOnConnect) clockOnConnect()
            } else if (versionEcho != null) {
                echoOnly += 1
                if (echoOnly < VERSION_TRIES) continue
                fwKind = FirmwareKind.OTHER
                mode = MeterMode.FIRMWARE
                event("the meter echoed the version question without a version: not the open firmware's fast build")
            } else {
                val b = bootProbe()
                if (b != null) {
                    link.link2Expected = false             // the bootloader answers plain
                    setBootloaderMode(b)
                    event("update-mode probe: bootloader $b")
                    releaseCheckNow()
                } else {
                    event("update-mode probe: no answer")
                    sleep(VERSION_RETRY)
                }
            }
        }
    }

    /** One version question (after an update, on a link that survived the restarts). */
    suspend fun askVersionOnce() {
        versionAnswer = null
        try {
            link.send(Frames.versionRequest)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e                                    // cancelled: not a dead link
        } catch (_: Exception) {
            return
        }
        waitFor(VERSION_WAIT) { versionAnswer != null }
        val v = versionAnswer ?: return
        event("version question on the kept link: answer $v")
        fwKind = FirmwareKind.FAST
        version = v
        bootloader = askBootloader()
        mode = MeterMode.FIRMWARE
    }

    fun setBootloaderMode(v: Version) {
        bootloader = v.bootloaderText
        mode = MeterMode.BOOTLOADER
    }

    fun stopLink2() {
        l2c.reset()
        link.link2Expected = false
    }

    private suspend fun releaseCheckNow() {
        lastReleaseCheck = Instant.now()
        checkRelease()
    }

    /** Every 30 minutes while connected (setting "at every connection"). */
    private suspend fun recheckReleases() {
        if (!connected || mode == MeterMode.UNKNOWN || update.active || prefs.updateCheck != UpdateCheck.CONNECT ||
            Instant.now().timeIntervalSince(lastReleaseCheck) < RELEASE_RECHECK
        ) return
        releaseCheckNow()
    }

    private suspend fun askBootloader(): String? {
        repeat(BL_ASK_TRIES) {
            blAnswer = null
            try {
                link.send(Frames.blVersionRequest)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                    // cancelled: not a dead link
            } catch (_: Exception) {
                return null
            }
            waitFor(VERSION_WAIT) { blAnswer != null }
            event("bootloader question: ${blAnswer ?: "no answer"}")
            blAnswer?.let { return it }
        }
        return null
    }

    private suspend fun bootProbe(): Version? {
        if (opsBusy != null) return null
        opsBusy = "update-mode probe"
        try {
            val s = Sender { link.send(it) }
            sender = s
            return try {
                s.bootVersion()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                    // cancelled: not a dead link
            } catch (_: Exception) {
                null
            }
        } finally {
            opsBusy = null
            sender = null
        }
    }

    /** The sender for page Ld; with our own module firmware several packets are on the way at a time. */
    internal fun newSender(): Sender {
        val l = link
        return Sender(if (l.fastWrite) { p -> l.send(p, confirm = false) } else null) { l.send(it) }
    }

    // MARK: exclusive use of the link (companion _ops)

    /**
     * Runs `job` with the link to itself: a page Ld sender and the 0x82 answer queue cleared.  Refused when not
     * connected, during an update, while another operation runs after `wait`, or (needDesk) without page Ld on a
     * firmware before F-1.33.  From F-1.33 on (meter API) a needDesk job shows page Ld itself (SHOW 39) and afterwards
     * the page shown before.
     */
    suspend fun <T> ops(what: String, needDesk: Boolean = true, wait: Double = 0.0, job: suspend (Sender) -> T): T {
        if (!connected) throw OpsError("not connected to a meter")
        if (updateActive && what != "update") throw OpsError("a firmware or bootloader update is running")
        val opens = needDesk && has(Feature.METER_API)
        if (needDesk && !desk && !opens) throw OpsError("show the SETUP page Ld on the meter first (Bluetooth on, logging off)")
        val end = Instant.now().addingTimeInterval(wait)
        while (opsBusy != null) {
            if (!Instant.now().isBefore(end)) throw OpsError("the link is busy: ${opsBusy ?: "another operation"}")
            sleep(0.05)
        }
        if (needDesk && !desk && !opens) throw OpsError("show the SETUP page Ld on the meter first (Bluetooth on, logging off)")
        opsBusy = what
        busyText = what
        val s = newSender()
        sender = s
        extAnswers.clear()
        var back: Int? = null
        try {
            if (needDesk && !desk) back = openLd(s)
            return job(s)
        } finally {
            back?.let { closeLd(it) }
            sender = null
            opsBusy = null
            busyText = ""
        }
    }

    /** The meter's WHERE answer (meter API, F-1.33 on). */
    suspend fun whereAnswer(c: CardClient): MeterWhere {
        val (st, _, data) = c.request(CardProtocol.tWhere, timeout = SHOW_WAIT, retries = 2, answer = CardProtocol.answerHead + 5)
        return (if (st == 0) MeterWhere.of(data) else null)
            ?: throw OpsError("the meter did not say which page it shows (status $st)")
    }

    /**
     * Shows page Ld for an operation (SHOW 39): the page shown before (to show again afterwards), or null when page Ld
     * was already shown.  Refused with the meter's reason when it cannot show the page.
     */
    private suspend fun openLd(s: Sender): Int? {
        val c = cardClient()
        val w = whereAnswer(c)
        if (w.onLd) {
            desk = true
            return null
        }
        val st = try {
            c.request(CardProtocol.tShow, byteArrayOf(CardProtocol.itemLd.toByte()), timeout = SHOW_WAIT, retries = 2,
                      answer = CardProtocol.answerHead).first
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // the answer lost, not the request: the page can be Ld now
            val now = try { whereAnswer(c) } catch (x: kotlinx.coroutines.CancellationException) { throw x } catch (_: Exception) { null }
            if (now != null && now.onLd) {
                desk = true
                closeLd(w.item)
            }
            throw OpsError("the meter did not answer the request to show page Ld (${e.message})")
        }
        if (st != 0) throw OpsError("the meter cannot show page Ld now" + (w.refusal?.let { ": $it" } ?: " (status $st)"))
        val end = Instant.now().addingTimeInterval(LD_OPEN_WAIT)
        while (Instant.now().isBefore(end)) {
            if (s.probe(timeout = DESK_PROBE_TIMEOUT)) {
                desk = true
                plainOnLd()
                event("page Ld shown by the app (SHOW, page ${w.item} before)")
                return w.item
            }
        }
        closeLd(w.item)
        throw OpsError("the meter did not answer on page Ld after the request to show it")
    }

    /**
     * After an operation for which the app showed page Ld: the page shown before again (SHOW item), so the readings
     * come again; a failure is only noted (the page can still be left with LEAVE or SETUP).
     */
    private suspend fun closeLd(item: Int) {
        if (item == CardProtocol.itemLd) return
        try {
            val (st, _, _) = withContext(NonCancellable) {
                cardClient().request(CardProtocol.tShow, byteArrayOf(item.toByte()), timeout = SHOW_WAIT, retries = 2,
                                     answer = CardProtocol.answerHead)
            }
            event("page $item shown again by the app (SHOW: status $st)")
            if (st == 0) desk = false
        } catch (e: Exception) {
            event("page $item not shown again: ${e.message}")
        }
    }

    /**
     * Desk mode: no status frame for DESK_STALE seconds on a connected meter with the transfer -> ask; an answer means
     * page Ld.  Any status frame ends desk.
     */
    private suspend fun watchDesk() {
        if (!connected || updateActive || mode == MeterMode.BOOTLOADER || fwKind == FirmwareKind.OTHER || opsBusy != null) return
        lastFrameAt?.let { if (Instant.now().timeIntervalSince(it) < DESK_STALE) return }
        try {
            val was = desk
            val now = ops("page check", needDesk = false) { it.probe(timeout = DESK_PROBE_TIMEOUT) }
            desk = now
            if (now && !was) {
                event("page Ld shown")
                plainOnLd()
            }
        } catch (_: OpsError) {
            return
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            desk = false
        }
    }

    /**
     * Page Ld answered: when the decoder has not locked on link-2 blocks the meter sends plain bytes, so they stop
     * passing the decoder (it holds bytes back while it hunts).  link2Connect sets link2Expected again.
     */
    fun plainOnLd() {
        if (link.link2Expected && !link.link2.locked && !l2c.on) link.link2Expected = false
    }

    /**
     * True when LEAVE is sent: the firmware takes it (F-1.17 on), or its version is not known because the app connected
     * while page Ld was shown (the version is asked once the page is left): LEAVE is tried then.
     */
    val canLeaveLd: Boolean get() = has(Feature.LEAVE_LD) || (desk && version == null && fwKind == FirmwareKind.UNKNOWN)

    /** Leave page Ld from the phone (keys do not reach the meter there); F-1.17 on. */
    suspend fun leaveLd() {
        val old = "this firmware (${version ?: "unknown"}) cannot be told to leave the page Ld: press SETUP on the meter"
        if (!canLeaveLd) throw OpsError(old)
        try {
            ops("leave page Ld", needDesk = false, wait = 2.5) {
                if (!desk) throw OpsError("page Ld is not shown")
                it.leave()
            }
        } catch (e: TransferError) {
            if (!has(Feature.LEAVE_LD)) throw OpsError(old)     // version not known: a firmware before F-1.17 does not answer
            throw e
        }
        event("page Ld left by the app (LEAVE request)")
    }

    // MARK: keys

    /** Send a key frame and wait for its echo (several tries); true when echoed. */
    suspend fun keyWithEcho(code: Int, tries: Int = XDIAG_TRIES, wait: Double = XDIAG_WAIT): Boolean {
        val f = Frames.keyFrame(code)
        repeat(tries) {
            keyEcho = null
            link.send(f)
            waitFor(wait) { keyEcho?.contentEquals(f) == true }
            if (keyEcho?.contentEquals(f) == true) return true
        }
        return false
    }

    enum class Link2Start { ECHO, BLOCKS }

    /**
     * Key code 0xA8 (link 2 on): ECHO when the meter echoed it, BLOCKS when link 2 blocks came without the echo, null
     * when neither.  P7 (2026-12-13, a meter with F-1.40): a second 0xA8 while the meter's link 2 already runs stopped
     * every transmission of F-1.31 .. F-1.40 until 0xFD (firmware ble/link2.s l2_request).  So 0xA8 is sent again only
     * when, since the last send, no link 2 block came, the decoder is not locked, and a plain status frame came (the
     * meter's link 2 is off while it sends those); with nothing at all it is not sent again (the alive check deals
     * with a silent link).
     */
    suspend fun link2Request(): Link2Start? {
        val f = Frames.keyFrame(0xA8)
        val first = link.link2.stats.blocks
        repeat(XDIAG_TRIES) {
            keyEcho = null
            val blocks0 = link.link2.stats.blocks
            val plain0 = link.plainStatus
            link.send(f)
            waitFor(XDIAG_WAIT) { keyEcho?.contentEquals(f) == true }
            if (keyEcho?.contentEquals(f) == true) return Link2Start.ECHO
            if (link.link2.locked || link.link2.stats.blocks != blocks0) return Link2Start.BLOCKS   // its echo was lost
            if (link.plainStatus == plain0) return null                                             // no answer at all
        }
        return if (link.link2.stats.blocks != first) Link2Start.BLOCKS else null
    }

    suspend fun press(key: MeterKey, long: Boolean = false) {
        if (!connected) throw OpsError("not connected to a meter")
        if (mode == MeterMode.BOOTLOADER) throw OpsError("the meter is in its update mode: no keys")
        if (desk) throw OpsError("page Ld owns the link: leave it on the meter before using the keys")
        val ok = ops("key", needDesk = false, wait = 2.5) {
            if (desk) throw OpsError("page Ld owns the link: leave it on the meter before using the keys")
            keyWithEcho(key.code(long), tries = 1, wait = KEY_ECHO_WAIT)
        }
        if (!ok) {
            throw OpsError("the meter did not confirm the key (page Ld shown, an SD access running, or the link is not ready); try again")
        }
    }

    // MARK: extended diagnosis (F-1.15 on)

    private suspend fun xdiagConnect() {
        if (!prefs.extendedDiagnosis) return
        if (!has(Feature.EXTENDED_DIAGNOSIS)) {
            event("extended diagnosis: not switched on, the meter has ${version ?: "?"} (F-1.15 or newer needed)")
            return
        }
        val ok = try {
            ops("extended diagnosis on", needDesk = false, wait = 2.5) { keyWithEcho(0x93) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e                                    // cancelled: not a dead link
        } catch (_: Exception) {
            false
        }
        event("extended diagnosis on: " + if (ok) "confirmed" else "no echo")
    }

    // MARK: link 2 (old BLE112 module, F-1.31 on)

    private val paceKey: String? get() = link.deviceID

    private fun paceSaved(): Int? {
        val k = paceKey ?: return null
        val v = prefs.linkPaces[k] ?: return null
        if (prefs.linkPacesBy != AppInfo.version || v < 0 || v >= PACE_TICKS.size) return null
        return v
    }

    private fun paceSave(idx: Int) {
        val k = paceKey ?: return
        val base = if (prefs.linkPacesBy != AppInfo.version) emptyMap() else prefs.linkPaces
        prefs = prefs.copy(linkPaces = base + (k to idx), linkPacesBy = AppInfo.version)
    }

    private suspend fun link2Connect() {
        if (!link2Supported) {
            if (link.module == BluetoothModule.OWN && link.link2.locked) link2End()
            return
        }
        val idx = paceSaved() ?: PACE_START
        try {
            val failed = ops("link 2", needDesk = false, wait = 2.5) {
                if (desk) throw OpsError("page Ld owns the link")
                if (!keyWithEcho(0xAA + idx)) return@ops "the pace key"
                link.link2Expected = true                  // from the 0xA8 echo on the meter sends blocks
                when (link2Request()) {
                    Link2Start.ECHO -> null
                    Link2Start.BLOCKS -> {
                        event("link 2: no echo of 0xA8, but blocks arrive: the meter sends link 2")
                        null
                    }
                    null -> {
                        link.link2Expected = false
                        event("link 2: no echo of 0xA8 and no blocks")
                        ""
                    }
                }
            }
            if (failed != null) {
                if (failed.isNotEmpty()) event("link 2: no echo of $failed after $XDIAG_TRIES tries")
                return
            }
        } catch (e: Exception) {
            event("link 2: the meter was not told (${e.message})")
            return
        }
        l2c.on = true
        l2c.pace = idx
        l2c.clean = 0
        l2c.window = null
        event(fmt("link 2 on: readings in blocks with repair bytes, %.1f blocks a second", blocksPerSecond(idx)))
    }

    /** The meter still sends link 2 blocks from an earlier connection, but our own module firmware needs none: 0xFD ends
     *  them (ble/link2.s l2_off) and the readings come plain. */
    private suspend fun link2End() {
        try {
            val ended = ops("link 2 off", needDesk = false, wait = 2.5) {
                if (desk) return@ops null                  // page Ld takes every byte: 0xFD would not end the blocks
                val seen = link.plainStatus
                link.send(Frames.heartbeatOff)
                waitFor(3.0) { link.plainStatus != seen }
                link.plainStatus != seen
            } ?: return
            if (ended) link.link2Expected = false
            event(if (ended) "link 2 of an earlier connection ended"
                  else "link 2 of an earlier connection: no plain reading after 0xFD")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            event("link 2 of an earlier connection not ended: ${e.message}")
        }
    }

    private suspend fun paceChange(newIdx: Int, why: String) {
        val idx = max(0, min(PACE_TICKS.size - 1, newIdx))
        if (idx == l2c.pace) return
        val ok = ops("link 2 pace", needDesk = false) { keyWithEcho(0xAA + idx) }
        if (!ok) throw OpsError("the meter did not echo the pace")
        l2c.pace = idx
        l2c.clean = 0
        paceSave(idx)
        event(fmt("link 2: %.1f blocks a second (%s)", blocksPerSecond(idx), why))
    }

    private fun paceFail(why: String) {
        if (!l2c.on) return
        val idx = max(0, l2c.pace - PACE_DOWN)
        l2c.pace = idx
        paceSave(idx)
        event(fmt("link 2: %s; %.1f blocks a second saved for the next connection", why, blocksPerSecond(idx)))
    }

    /**
     * Every PACE_WINDOW seconds (link 2 on): a lost block -> PACE_DOWN steps slower; PACE_UP_CLEAN clean windows ->
     * one step faster; readings but no blocks -> the meter left link 2: asked again.
     */
    private suspend fun paceStep(now: Instant) {
        if (!l2c.on) return
        if (!connected || desk || updateActive || mode != MeterMode.FIRMWARE) {
            l2c.window = null
            return
        }
        val s = link.link2.stats
        val cur = PaceWindow(now, s.lost, s.blocks, statusFrames)
        val w = l2c.window
        if (w == null) {
            l2c.window = cur
            return
        }
        if (now.timeIntervalSince(w.time) < PACE_WINDOW) return
        l2c.window = cur
        try {
            if (s.blocks == w.blocks && statusFrames > w.statusFrames) {
                val ok = ops("link 2", needDesk = false) {
                    if (!keyWithEcho(0xAA + l2c.pace)) false else link2Request() != null
                }
                event(if (ok) "link 2 set again (the meter had left it)" else "link 2: the meter did not echo")
                return
            }
            val lost = s.lost - w.lost
            if (lost > 0) {
                paceChange(l2c.pace - PACE_DOWN, fmt("%d blocks lost in %.0f s", lost, PACE_WINDOW))
                return
            }
            l2c.clean += 1
            if (l2c.clean >= PACE_UP_CLEAN && l2c.pace < PACE_TICKS.size - 1) {
                paceChange(l2c.pace + 1, fmt("no block lost for %.0f s", PACE_UP_CLEAN * PACE_WINDOW))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            event("link 2 pace: ${e.message}")
        }
    }

    // MARK: heartbeat (IMP-56, F-1.26)

    /**
     * While connected and not on page Ld or in the bootloader: 0xFE when nothing was written for HB_SEND; when no byte
     * came from the meter for ALIVE_GAP outside page Ld, the version question (3 tries); no answer: the link is dead,
     * connect again.  While the link is down and wanted: after OFFLINE_AFTER the meter is offline.
     */
    private suspend fun heartbeatStep(now: Instant) {
        if (!connected) {
            val l = lostSince
            if (link.state == LinkState.IDLE || !link.want) {
                lostSince = null
                offline = false
            } else if (l == null) {
                lostSince = now
            } else if (!offline && now.timeIntervalSince(l) >= OFFLINE_AFTER) {
                offline = true
                event(fmt("the meter is offline: no connection for %.0f s", now.timeIntervalSince(l)))
            }
            return
        }
        lostSince = null
        offline = false
        if (aliveBytes != link.rxBytes) {
            aliveAt = now
            aliveBytes = link.rxBytes
        }
        val quiet = hbQuiet || desk || mode == MeterMode.BOOTLOADER || updateActive
        if (!quiet && now.timeIntervalSince(link.lastWrite) >= HB_SEND) {
            try {
                link.send(Frames.heartbeatOn)
                hb.sent += 1
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                    // cancelled: not a dead link
            } catch (_: Exception) {
                // the next second tries again
            }
        }
        if (quiet || mode != MeterMode.FIRMWARE || now.timeIntervalSince(aliveAt) < ALIVE_GAP) return
        val answered: Boolean = try {
            ops("alive check", needDesk = false) {
                hb.probes += 1
                keyWithEcho(0x90)
            }
        } catch (_: OpsError) {
            return                                         // the link is busy: next second
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (answered || link.rxBytes != aliveBytes) {
            aliveAt = Instant.now()
            aliveBytes = link.rxBytes
            return
        }
        hb.dead += 1
        event(fmt("the meter did not answer for %.0f s (3 questions): connecting again", Instant.now().timeIntervalSince(aliveAt)))
        paceFail("the link stalled")
        aliveAt = Instant.now()
        aliveBytes = link.rxBytes
        try {                                              // P7: frees a meter with F-1.31 .. F-1.40 stuck after a second 0xA8
            link.send(Frames.heartbeatOff)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // a dead link: the reconnect goes on
        }
        link.connect(link.deviceID ?: link.address)
    }

    // MARK: clock

    /**
     * Set the meter's clock from NTP: query, wait for the next whole second of the server's time, send the frame for
     * that second, wait for the echo.
     */
    suspend fun syncTime(server: String? = null): String {
        val srv = (server ?: prefs.ntpServer).trim()
        if (srv.isEmpty()) throw OpsError("no NTP server given")
        if (!connected) throw OpsError("not connected to a meter")
        val a = NTPClient.query(srv)
        val target = floor(a.now.timeIntervalSince1970) + 1
        val wait = target - (Instant.now().timeIntervalSince1970 + a.offset)
        if (wait > 0) sleep(wait)
        val date = instantOfEpochSeconds(target)
        val f = MeterClock.clockFrame(date)
        clockEcho = null
        link.send(f)
        waitFor(2.0) { clockEcho?.contentEquals(f) == true }
        if (clockEcho?.contentEquals(f) != true) throw OpsError("the meter did not confirm the time (no echo); try again")
        if (srv != prefs.ntpServer) prefs = prefs.copy(ntpServer = srv)
        val text = CLOCK_FORMAT.format(date)
        clock.last = text
        clock.offset = a.offset
        clock.delay = a.delay
        event(fmt("clock set to %s (phone clock offset %+.3f s, round trip %.3f s)", text, a.offset, a.delay))
        return text
    }

    private suspend fun clockOnConnect() {
        clock.auto = try {
            "set on connect to " + syncTime()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "not set on connect: ${e.message}"
        }
    }

    // MARK: recording

    /** Starts a CSV recording (and the voice notes when the setting is on); throws when it cannot start. */
    suspend fun startRecording() {
        if (recording || recordingClosing) return
        MeterService.userAction()
        val withNotes = prefs.voiceNotes
        if (withNotes) voice.authorize()                   // refused -> nothing is recorded
        val mode = if (prefs.logTrigger == LogTriggerMode.VOICE && !withNotes) LogTriggerMode.EVERY else prefs.logTrigger
        val trigger = LogTrigger(mode, prefs.triggerInterval, prefs.triggerChange)
        val u = recorder.begin(prefs.csv, withNotes, trigger)
        voiceHeard = ""
        voiceNotes = 0
        if (withNotes) {
            voice.onPhrase = { p ->
                recorder.add(p)
                voiceNotes = recorder.notes
            }
            voice.onHeard = { text -> voiceHeard = text }
            voice.onStatus = { s -> voiceStatus = s }
            try {
                voiceListening = true                      // the service takes the microphone type before the recogniser starts
                syncService()
                voice.start()
                voiceStatus = ""
            } catch (e: Exception) {
                voiceListening = false
                voiceStatus = ""
                recorder.end()
                u.delete()
                syncService()
                throw e
            }
        }
        recording = true
        recordingFile = u
        recordingRows = 0
        recordingStart = recorder.start
        event("recording to ${u.name}" + (if (withNotes) " with voice notes" else "") +
            (if (trigger.mode == LogTriggerMode.EVERY) "" else ", rows ${trigger.mode.label}"))
        syncService()
    }

    fun stopRecording() {
        if (!recording) return
        recording = false
        recordingClosing = true                            // no more readings; the last phrase may follow
        voice.stop {
            val u = recorder.end()
            voiceListening = false
            recordingClosing = false
            if (u != null) {
                event("recording stopped: ${recorder.rows} rows" +
                    (if (recorder.notes > 0) ", ${recorder.notes} voice notes" else "") + " in ${u.name}")
            }
            syncService()
        }
    }

    fun resetStats() {
        session.resetStats()
        session = session
    }

    // MARK: helpers

    suspend fun sleep(s: Double) {
        delay((max(0.0, s) * 1000).toLong())
    }

    suspend fun waitFor(s: Double, cond: () -> Boolean) {
        val end = Instant.now().addingTimeInterval(s)
        while (Instant.now().isBefore(end) && !cond()) sleep(0.02)
    }

    companion object {
        // timings (companion app.py)
        const val KEY_ECHO_WAIT = 1.0
        const val VERSION_WAIT = 2.0
        const val VERSION_RETRY = 10.0
        const val VERSION_TRIES = 3
        const val BL_ASK_TRIES = 3
        const val XDIAG_TRIES = 3
        const val XDIAG_WAIT = 2.0
        const val DESK_STALE = 4.0
        const val DESK_PROBE_TIMEOUT = 1.5
        const val SHOW_WAIT = 3.0                          // seconds for the answer to WHERE / SHOW (sent twice at most)
        const val LD_OPEN_WAIT = 5.0                       // seconds for page Ld to answer the status request after SHOW 39
        const val HB_SEND = 5.0
        const val ALIVE_GAP = 8.0
        const val OFFLINE_AFTER = 60.0
        val PACE_TICKS = listOf(30, 25, 20, 17, 14, 12, 10, 8, 7)
        const val PACE_START = 2
        const val PACE_WINDOW = 10.0
        const val PACE_UP_CLEAN = 3
        const val PACE_DOWN = 2
        const val STALE_AFTER = 3.0                        // a reading older than this is shown as stale
        const val RELEASE_RECHECK = 1800.0
        const val RESTART_POLL = 1.0

        val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

        fun blocksPerSecond(idx: Int): Double = 1.0 / (PACE_TICKS[idx].toDouble() * Link2Block.tick)

        /** String.format with the US locale: decimal points in the event texts, as the iPhone's String(format:). */
        fun fmt(format: String, vararg args: Any?): String = String.format(Locale.US, format, *args)
    }
}

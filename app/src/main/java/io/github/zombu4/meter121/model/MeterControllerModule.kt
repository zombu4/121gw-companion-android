// The steps of the Module page: the BLE112 module with our module firmware (kit Module.kt; companion module_ops.py).
// Reads its state and settings, changes them (a new speed through the meter's link watch), and backs up, installs and
// restores its firmware through the meter (key codes 0xB3 and 0xBC, the meter's debug wires to the module needed).
// One step at a time; the page follows ModuleState.

package io.github.zombu4.meter121.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.zombu4.meter121.kit.BluetoothModule
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.kit.Frames
import io.github.zombu4.meter121.kit.Module
import io.github.zombu4.meter121.link.LinkError
import io.github.zombu4.meter121.link.LinkState
import io.github.zombu4.meter121.link.MeterLink
import io.github.zombu4.meter121.service.MeterService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The meter's STATUS 120 and 125 as read. */
data class ModuleStatus(val readOut: Int, val write: Int)

/** The chosen module firmware file. */
class ModuleFile(val name: String, val data: ByteArray, val ours: Boolean)

/** The fresh read-out of the connected meter's module: the saved file and its bytes. */
class ModuleBackup(val file: File, val data: ByteArray)

class ModuleState {
    var op by mutableStateOf("")                       // "read", "settings", "backup", "install" while busy
    var message by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var follow by mutableStateOf<Boolean?>(null)       // the meter answers key code 0xBD
    var state by mutableStateOf<Module.State?>(null)
    var settings by mutableStateOf<Module.Settings?>(null)
    var status by mutableStateOf<ModuleStatus?>(null)
    var backup by mutableStateOf<ModuleBackup?>(null)
    var staged by mutableStateOf<ModuleFile?>(null)
    var progress by mutableStateOf<Double?>(null)      // of a card download or a file sent
    val busy: Boolean get() = op.isNotEmpty()
    private var address: String? = null

    /** A new connection: to another meter, what was read and the backup belong to the module of the old one.  The same
     *  meter comes back after each read-out, write and speed change: those keep it. */
    fun connectionNew(newAddress: String?) {
        if (newAddress == address) return
        address = newAddress
        backup = null
        follow = null
        state = null
        settings = null
        status = null
        error = null
        message = ""
    }
}

private const val FOLLOW_TRIES = 2                     // key 0xBD sent this often, FOLLOW_WAIT each, before the meter counts as silent
private const val FOLLOW_WAIT = 1.5
private const val WATCH_ARM = 1.0                      // s after 0xFE before the settings write (the meter's watch is on by then)
private const val AWAY = 25.0                          // s without a connection: the meter's watch switches the module off after
                                                       // 15 s without a byte and on again 5 s later (firmware ble/heartbeat.s)
private const val BACK_WAIT = 60.0                     // s for the link to come back after AWAY
private const val RUN_WAIT = 600.0                     // s for a read-out or a whole-image write before the page gives up waiting
private const val GONE_WAIT = 15.0                     // s for the link to drop after a key code that stops it
private const val LEAVE_WAIT = 5.0                     // s for page Ld to be gone after LEAVE
private const val VERSION_BACK_WAIT = 20.0             // s for the meter's version answer on a new connection

private val BACKUP_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())

/** Folder of the module backups, beside the card downloads. */
fun MeterController.moduleFolder(): File {
    val base = app.getExternalFilesDir(null) ?: app.filesDir
    return File(base, "121GW/module")
}

private fun MeterController.moduleRefusal(): String? = when {
    !connected -> "not connected to a meter"
    updateActive -> "a firmware or bootloader update is running"
    card.busy -> "a card operation is running: ${card.op}"
    !desk && !has(Feature.METER_API) -> "show the SETUP page Ld on the meter (Bluetooth on, logging off)"
    else -> null
}

private fun MeterController.moduleRun(op: String, job: suspend () -> Unit) {
    val m = modulePage
    if (m.busy) return
    val reason = moduleRefusal()
    if (reason != null) {
        m.error = reason
        return
    }
    m.op = op
    m.error = null
    m.message = ""
    m.progress = null
    MeterService.userAction()
    syncService()
    scopeLaunch {
        try {
            job()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            m.error = e.message ?: e.toString()
        }
        event("module $op: " + (m.error?.let { "failed: $it" } ?: "done"))
        m.progress = null
        m.op = ""
        syncService()
    }
}

private fun MeterController.requireOwnModule() {
    if (link.module != BluetoothModule.OWN) throw OpsError("the module of this meter does not run our module firmware")
}

/**
 * True when the meter answers key code 0xBD with FB 01 FA: it follows the module's settings and writes module firmware
 * (F-1.51 built with BLE_BAUD_PROBE = 1).  0xBD is sent only to F-1.51 and newer fast firmware: older firmware takes it
 * as a remote key.  Page Ld is left first: it takes every byte, so no key reaches the meter there.
 */
private suspend fun MeterController.moduleFollows(): Boolean {
    val v = versionNumber                              // null unless the fast firmware
    if (v == null || v < Module.followMin) return false
    moduleLeaveLd()
    return ops("module 0xBD", needDesk = false, wait = 2.5) {
        var seen = false
        var tries = 0
        while (!seen && tries < FOLLOW_TRIES) {
            followSeen = false
            link.send(Frames.keyFrame(Module.followCode))
            waitFor(FOLLOW_WAIT) { followSeen }
            seen = followSeen
            tries += 1
        }
        seen
    }
}

/** (STATUS 120, STATUS 125) of page Ld (the page is shown for the read and the one before shown again).  STATUS 125
 *  exists only in the build with BLE_BAUD_PROBE = 1: call this only for a meter that answered 0xBD. */
private suspend fun MeterController.moduleStatus(): Pair<Int, Int> =
    ops("module status", wait = 2.5) { s -> s.statusValue(Module.statusReadOut) to s.statusValue(Module.statusWrite) }

private suspend fun MeterController.moduleLeaveLd() {
    if (!desk) return
    leaveLd()
    waitFor(LEAVE_WAIT) { !desk }
    if (desk) throw OpsError("the meter did not leave page Ld")
}

/** The link drops (the meter powers the module off), then comes back; then the meter's version answer on the new
 *  connection: the meter talks over the link at the module's speed, and page Ld operations know the firmware again. */
private suspend fun MeterController.moduleWaitBack(goneFirst: Boolean, timeout: Double) {
    if (goneFirst) waitFor(GONE_WAIT) { link.state != LinkState.CONNECTED }
    waitFor(timeout) { connected }
    if (!connected) throw OpsError("the meter did not come back on Bluetooth within ${timeout.toInt()} s")
    val answered = { mode == MeterMode.FIRMWARE && versionNumber != null }
    waitFor(VERSION_BACK_WAIT, answered)
    if (!answered()) {
        throw OpsError("the module is back, but the meter does not answer over it within ${VERSION_BACK_WAIT.toInt()} s")
    }
    sleep(1.0)
}

/**
 * Send a key code whose step stops the link (0xB3, 0xBC); STATUS 120 and 125 read after it, and Module.notRun when the
 * run counter did not move on by one.  [lost] is added to the error when the link does not come back.
 */
private suspend fun MeterController.moduleKeyRun(code: Int, what: String, lost: String = ""): Pair<Int, Int> {
    val before = moduleStatus().first
    moduleLeaveLd()
    modulePage.message = what
    // sent once and no echo awaited: the meter cuts the module's power right after its own UART has sent the echo, so the
    // echo can be lost on the air; a second send could run the step twice.  The run counter read after the reconnect
    // tells whether the meter ran it.
    ops("module key", needDesk = false, wait = 2.5) {
        // the meter can cut the module before the write is confirmed: a write error is not the end of the step,
        // the reconnect and the run counter below decide
        try {
            link.send(Frames.keyFrame(code))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }
    try {
        moduleWaitBack(goneFirst = true, timeout = RUN_WAIT)
    } catch (e: OpsError) {
        throw OpsError((e.message ?: "") + (if (lost.isEmpty()) "" else ".  $lost"))
    }
    val after = moduleStatus()
    if (!Module.ran(before, after.first)) throw OpsError(Module.notRun)
    return after
}

/** Writes the settings characteristic; a refusal names the module's two ATT error codes. */
private suspend fun MeterController.moduleWriteSettings(data: ByteArray) {
    try {
        link.writeOwn(MeterLink.OWN_SETTINGS, data)
    } catch (e: LinkError.AttRefused) {
        throw OpsError(Module.settingsRefused(e.message ?: e.toString()))
    }
}

private suspend fun MeterController.moduleReadSettings(): Module.Settings =
    Module.decodeSettings(link.readOwn(MeterLink.OWN_SETTINGS))

// MARK: the steps of the page

fun MeterController.moduleRead() {
    moduleRun("read") {
        requireOwnModule()
        val m = modulePage
        m.state = Module.parseState(link.readOwn(MeterLink.OWN_STATE))
        m.settings = moduleReadSettings()
        val follow = moduleFollows()
        m.follow = follow
        if (!follow) {
            m.status = null
        } else {
            val (readOut, write) = moduleStatus()
            m.status = ModuleStatus(readOut, write)
        }
    }
}

/** [power] 0..15 or Module.powerAuto, [speed] 19200 or 115200. */
fun MeterController.moduleApply(power: Int, speed: Int, name: String) {
    val data = try {
        Module.encodeSettings(power, speed, name)
    } catch (e: Exception) {
        modulePage.error = e.message
        return
    }
    moduleRun("settings") {
        requireOwnModule()
        val m = modulePage
        val old = moduleReadSettings()
        if (speed == old.speed) {
            moduleWriteSettings(data)                       // stored by the module when the link ends
            m.settings = moduleReadSettings()
            m.message = "saved; the module stores it when the connection ends"
        } else {
            moduleChangeSpeed(data, speed)
        }
    }
}

private suspend fun MeterController.moduleChangeSpeed(data: ByteArray, speed: Int) {
    val m = modulePage
    if (!moduleFollows()) {
        throw OpsError("this meter does not follow a new module speed (it needs firmware F-1.51 built with BLE_BAUD_PROBE = 1); " +
            "the speed was not changed")
    }
    moduleLeaveLd()
    m.message = "changing the speed: the meter switches the module off and on (${AWAY.toInt()} s)"
    val id = link.deviceID ?: link.address
    hbQuiet = true                                          // no heartbeat while away; 0xFE once by hand
    try {
        ops("module speed", needDesk = false, wait = 2.5) {
            link.send(Frames.heartbeatOn)
            sleep(WATCH_ARM)
            moduleWriteSettings(data)
            link.disconnect()                               // no 0xFD: the meter's watch stays on and cycles the module
        }
        syncService()
        sleep(AWAY)
    } finally {
        hbQuiet = false
    }
    connect(id)
    try {
        moduleWaitBack(goneFirst = false, timeout = BACK_WAIT)    // the version answer: frames arrive at the new speed
        val st = Module.parseState(link.readOwn(MeterLink.OWN_STATE))
        m.state = st
        if (st.speed != speed) throw OpsError("the module came back at ${st.speed ?: "an unknown speed"} instead of $speed")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw OpsError("${e.message ?: e.toString()}; ${Module.speedLost}")
    }
    m.message = "the module and the meter run at $speed"
}

/** 0xB3: the module read out to the card as BLE112.BIN, copied to the phone with the time in its name; the backup kept
 *  for the install check. */
private suspend fun MeterController.moduleDoBackup(): ModuleBackup {
    val m = modulePage
    val result = moduleKeyRun(Module.backupCode, "reading the module out to the card as ${Module.backupName}").first and 0xFF
    if (result != Module.readOutDone) throw OpsError("read-out: ${Module.readOutText(result)}")
    m.message = "copying ${Module.backupName} from the card"
    val folder = moduleFolder()
    val path = ops("module backup", wait = 2.5) {
        val c = cardClient()
        val l = link
        c.damage = { l.l2Damage() }
        newCard(c).download(Module.backupName, folder, Module.flashSize.toLong()) { done, total ->
            m.progress = if (total > 0) done.toDouble() / total.toDouble() else 1.0
        }
    }
    val backup = withContext(Dispatchers.IO) {
        val data = path.readBytes()
        if (data.size != Module.flashSize) {
            throw OpsError("${path.name} has ${data.size} bytes, not ${Module.flashSize}")
        }
        val stamped = File(folder, "BLE112-${BACKUP_TIME.format(Instant.now())}.BIN")
        if (!path.renameTo(stamped)) throw OpsError("${path.name} could not be renamed to ${stamped.name}")
        ModuleBackup(stamped, data)
    }
    m.progress = null
    m.backup = backup
    return backup
}

private suspend fun MeterController.moduleNeedFollow() {
    if (!moduleFollows()) {
        throw OpsError("this meter does not read or write the module (it needs firmware F-1.51 built with BLE_BAUD_PROBE = 1 " +
            "and the debug wires to the module)")
    }
}

fun MeterController.moduleBackup() {
    moduleRun("backup") {
        requireOwnModule()
        moduleNeedFollow()
        modulePage.message = "backup saved: ${moduleDoBackup().file.name}"
    }
}

/** Keep a module firmware file the user chose; checked against the backup at install. */
fun MeterController.moduleStage(name: String, data: ByteArray?) {
    val m = modulePage
    if (m.busy) return
    val plain = name.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() }.take(64).ifEmpty { "file" }
    m.error = null
    if (data == null) {
        m.error = "$plain could not be read"
    } else if (data.size != Module.flashSize) {
        m.error = "$plain has ${data.size} bytes; a module firmware file has ${Module.flashSize}"
    } else {
        m.staged = ModuleFile(plain, data, Module.isOurImage(data))
    }
}

/** Write the chosen module firmware file (our image, or a backup of this module) through the meter, after the user typed
 *  MODULE.  A fresh backup is made first. */
fun MeterController.moduleInstall(confirm: String) {
    if (confirm != MODULE_WORD) {
        modulePage.error = "type $MODULE_WORD to write the module"
        return
    }
    moduleRun("install") {
        requireOwnModule()
        val m = modulePage
        val file = m.staged ?: throw OpsError("choose the module firmware file first")
        moduleNeedFollow()
        // a fresh backup first: BLE112.BIN on the card is then this module's read-out, which the meter compares page 63
        // with (blewrite.s bwf_p63_same), and the phone keeps a copy of what is overwritten
        val backup = moduleDoBackup()
        val install = Module.installCheck(file.data, backup.data)
        m.message = "sending ${file.name} to the card as ${Module.imageName}"
        val deflate: ((ByteArray) -> ByteArray?)? = if (has(Feature.PACKED)) Zip::deflate else null
        ops("module file", wait = 2.5) { s ->
            val progress = scopeLaunch {
                while (true) {
                    m.progress = if (s.total > 0) s.done.toDouble() / s.total.toDouble() else 0.0
                    delay(200)
                }
            }
            try {
                s.run(install.bytes, Module.kindModule, deflate)
            } finally {
                progress.cancel()
            }
        }
        m.progress = null
        val result = moduleKeyRun(
            Module.writeCode, "the meter writes the module (its Bluetooth is off meanwhile)",
            "If the write stopped after the module was erased: " + Module.recovery,
        ).second and 0xFF
        if (result in Module.writeDone) {
            val done = if (install.kind == Module.ImageKind.IMAGE) "installed" else "restored"
            m.message = "$done: ${Module.writeText(result)}"
        } else if (result in Module.stoppedAfterErase) {
            throw OpsError("${Module.writeText(result)}.  ${Module.recovery}")
        } else {
            throw OpsError(Module.writeText(result))
        }
    }
}

/** The word typed before the module is written. */
const val MODULE_WORD = "MODULE"

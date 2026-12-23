// Page Ld operations of the controller (ports Model/MeterController+Desk.swift, companion app.py: card_*, settings_*,
// diag_read): the SD card, the meter's SETUP settings and the transfer diagnosis.  Each runs with the link to itself
// (ops) and needs the page Ld.

package io.github.zombu4.meter121.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.zombu4.meter121.kit.BluetoothModule
import io.github.zombu4.meter121.kit.Card
import io.github.zombu4.meter121.kit.CardClient
import io.github.zombu4.meter121.kit.CardFile
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.kit.Link2Block
import io.github.zombu4.meter121.kit.MeterSettings
import io.github.zombu4.meter121.kit.SettingItem
import io.github.zombu4.meter121.kit.SettingsClient
import io.github.zombu4.meter121.kit.TransferDiagnosis
import io.github.zombu4.meter121.kit.Version
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant

/** The SD card page's state: the files, the free space, the running operation with its progress and result. */
class CardState {
    var files by mutableStateOf<List<CardFile>>(emptyList())
    var listed by mutableStateOf(false)
    var free by mutableStateOf<Long?>(null)
    var total by mutableStateOf<Long?>(null)
    var op by mutableStateOf("")                       // "list", "info", "download", "delete", "sync", "format" while busy
    var progress by mutableStateOf(0.0)
    var error by mutableStateOf<String?>(null)
    var result by mutableStateOf("")
    var lastSync by mutableStateOf<Instant?>(null)
    var lastFile by mutableStateOf<File?>(null)        // the file the last download saved (it can be shared)
    val busy: Boolean get() = op.isNotEmpty()
}

/** The meter's SETUP settings as last read. */
class SettingsState {
    var items by mutableStateOf<List<SettingItem>>(emptyList())
    var error by mutableStateOf<String?>(null)
}

data class DiagState(val values: List<Int> = emptyList(), val text: String = "")

/** Folder of the card downloads and the sync: the app's folder on the phone's storage (reachable by USB file transfer). */
fun MeterController.cardFolder(): File {
    val base = app.getExternalFilesDir(null) ?: app.filesDir
    return File(base, "121GW/card")
}

/** Seconds of one link-2 block at the current pace, 0 without link 2 (CardClient.l2Wait sizes each wait from it). */
val MeterController.l2BlockTime: Double
    get() = if (l2c.on) MeterController.PACE_TICKS[l2c.pace] * Link2Block.tick else 0.0

/** Card answers in small, adaptive pieces on every old BLE112 link, link 2 on or off: link 2 repairs damaged bytes inside
 *  a block, but a block the phone's Bluetooth loses takes the whole answer with it (GitHub issue 49). */
val MeterController.smallPieces: Boolean
    get() = carefulWanted

/** READZ for card reads: true from F-1.32; null while the version is not known (asked once); false otherwise. */
val MeterController.packedCard: Boolean?
    get() {
        if (has(Feature.PACKED)) return true
        if (version == null && fwKind != FirmwareKind.OTHER) return null
        return false
    }

fun MeterController.cardClient(): CardClient {
    val c = CardClient({ link.send(it) }, extAnswers)
    c.blockTime = l2BlockTime
    val l = link
    c.received = { l.rxBytes }
    return c
}

internal fun MeterController.newCard(c: CardClient): Card =
    Card(c, careful = smallPieces, packed = packedCard, ahead = link.module == BluetoothModule.OWN,
         aheadBytes = BluetoothModule.aheadBytes(link.mtu), inflate = Zip::inflate)

/** Run a card operation in the background of the page: one at a time, its progress and result in `card`. */
fun MeterController.cardRun(op: String, job: suspend (Card, CardClient) -> Unit) {
    if (card.busy) return
    card.op = op
    card.progress = 0.0
    card.error = null
    card.result = ""
    scopeLaunch {
        try {
            ops(op) {
                val c = cardClient()
                val l = link
                c.damage = { l.l2Damage() }        // E1h: careful pieces sent again early; pagers keep null
                cardCancel = { c.cancelled = true }
                job(newCard(c), c)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            card.error = e.message
            event("card $op: ${e.message}")
        }
        cardCancel = null
        card.op = ""
    }
}

fun MeterController.cardList() {
    cardRun("list") { c, _ ->
        val files = c.list()
        val info = c.info()
        card.files = files
        card.listed = true
        card.free = info.free
        card.total = info.total
        card.result = "${files.size} files"
    }
}

fun MeterController.cardDownload(f: CardFile) {
    cardRun("download") { c, _ ->
        val u = c.download(f.name, cardFolder(), f.size) { done, total ->
            card.progress = if (total > 0) done.toDouble() / total.toDouble() else 1.0
        }
        card.lastFile = u
        card.result = "saved ${u.name} (the app's folder 121GW/card)"
        event("card download: ${f.name}, ${f.size} bytes")
    }
}

fun MeterController.cardDelete(f: CardFile) {
    cardRun("delete") { c, _ ->
        c.delete(f.name)
        card.files = c.list()
        card.result = "deleted ${f.name}"
    }
}

fun MeterController.cardSync() {
    cardRun("sync") { c, _ ->
        val r = c.sync(cardFolder()) { done, total ->
            card.progress = if (total > 0) done.toDouble() / total.toDouble() else 1.0
        }
        card.lastSync = Instant.now()
        card.result = "${r.copied} copied, ${r.unchanged} unchanged" + if (r.skipped.isEmpty()) "" else ", ${r.skipped.size} skipped"
        event("card sync: ${card.result}")
    }
}

/** Format the card as exFAT (F-1.09 on with the two-part bootloader), after the user typed FORMAT. */
fun MeterController.cardFormat(confirm: String) {
    if (confirm != "FORMAT") {
        card.error = "type FORMAT to format the card"
        return
    }
    cardRun("format") { c, _ ->
        c.format()
        card.files = emptyList()
        card.result = "the card was formatted"
        event("card formatted")
    }
}

fun MeterController.cardStop() {
    cardCancel?.invoke()
}

// MARK: settings

fun MeterController.settingsClient(c: CardClient): SettingsClient =
    SettingsClient(
        c, hunt = has(Feature.HUNT), quiet = has(Feature.QUIET), paged = carefulWanted && has(Feature.LINK_ADAPT),
        userCont = has(Feature.USER_CONTINUITY), clamp = has(Feature.CLAMP),
    )

suspend fun MeterController.settingsGet() {
    settings.error = null
    try {
        val r = ops("settings", needDesk = !has(Feature.METER_API)) { settingsClient(cardClient()).read() }
        settings.items = r.items
        rememberLogging(r.items, r.interval)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        settings.error = e.message
    }
}

/** The meter's logging interval In and change threshold Ch, kept as the starting values of the Log page's trigger. */
private fun MeterController.rememberLogging(items: List<SettingItem>, interval: Int?) {
    var p = prefs
    items.firstOrNull { it.id == MeterSettings.changeID }?.let { p = p.copy(meterLogChange = it.value) }
    if (interval != null) p = p.copy(meterLogInterval = interval)
    prefs = p
}

suspend fun MeterController.settingsPut(id: Int, value: Int) {
    settings.error = null
    try {
        val items = ops("settings", needDesk = !has(Feature.METER_API)) { settingsClient(cardClient()).put(id, value) }
        settings.items = items
        rememberLogging(items, null)
        items.firstOrNull { it.id == id }?.let { event("setting ${it.code} set to ${it.text}") }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        settings.error = e.message
    }
}

// MARK: diagnosis

suspend fun MeterController.diagRead() {
    val n = if (versionNumber?.let { it >= Version(1, 1, 1) } == true) TransferDiagnosis.count else TransferDiagnosis.baseCount
    try {
        val stallsWanted = has(Feature.READ_STALL)
        val (v, stalls) = ops("diagnosis") { s ->
            val out = ArrayList<Int>()
            for (i in 0 until n) out.add(s.statusValue(i))
            out to (if (stallsWanted) s.statusValue(TransferDiagnosis.stallIndex) else null)
        }
        diag = DiagState(v, TransferDiagnosis.explain(v, stalls))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        diag = DiagState(emptyList(), e.message ?: "")
    }
}

// CARD (ports Views/CardView.swift): the meter's SD card while it shows the page Ld-bt (firmware F-1.05 or newer): the
// files with size, date and time, download (each window checked with a CRC-32), delete (cal.bin, EEVBlog.bin and
// BTLOAD.TMP are protected), free space, sync to a folder, format.  Companion CARD page.
//
// Android: the downloads and the sync go to the app's folder 121GW/card on the phone (the iPhone shows its Files app
// folder), so a downloaded file can be shared with the share sheet from this page.

package io.github.zombu4.meter121.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zombu4.meter121.kit.CardFile
import io.github.zombu4.meter121.kit.CardProtocol
import io.github.zombu4.meter121.kit.Feature
import io.github.zombu4.meter121.model.cardDelete
import io.github.zombu4.meter121.model.cardDownload
import io.github.zombu4.meter121.model.cardFormat
import io.github.zombu4.meter121.model.cardList
import io.github.zombu4.meter121.model.cardStop
import io.github.zombu4.meter121.model.cardSync
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val SYNC_TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())

@Composable
fun CardView() {
    val meter = LocalMeter.current
    val actions = LocalActions.current
    val c = bench()
    val scope = rememberCoroutineScope()
    var toDelete by remember { mutableStateOf<CardFile?>(null) }
    var formatting by remember { mutableStateOf(false) }
    var formatWord by remember { mutableStateOf("") }
    var leaveError by remember { mutableStateOf<String?>(null) }
    val card = meter.card
    val lock = if (card.busy) null else meter.lockReason

    BenchPage("Card") {
        lock?.let { NoteText("$it. On the meter: SETUP until the page Ld, Bluetooth on (Ld-bt), logging off.") }
        Row(Modifier.fillMaxWidth().alpha(if (lock != null) 0.4f else 1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BenchButton(if (card.listed) "Refresh" else "List files", onClick = { meter.cardList() }, accent = true, enabled = lock == null)
            BenchButton("Sync to folder", onClick = { meter.cardSync() }, enabled = lock == null)
            Spacer(Modifier.weight(1f))
            if (card.busy) BenchButton("Stop", onClick = { meter.cardStop() })
        }
        if (card.busy) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Caption(card.op + "…")
                BenchProgress(card.progress)
            }
        }
        card.error?.let { Footnote(it, color = Bench.bad) }
        if (card.result.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Footnote(card.result, Modifier.weight(1f))
                val f = card.lastFile
                if (f != null && card.result.startsWith("saved")) {
                    LinkButton("Share", onClick = { actions.share(f, "application/octet-stream") }, modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
        val free = card.free
        val total = card.total
        if (free != null && total != null) ValueRow("Free", byteCount(free) + " of " + byteCount(total))
        card.lastSync?.let { ValueRow("Last sync", SYNC_TIME.format(it)) }
        Hairline()
        Caption("Files")
        if (card.listed && card.files.isEmpty()) Footnote("No files on the card.")
        for (f in card.files) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(f.name, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                    SmallText(byteCount(f.size) + "  " + f.date + " " + f.time, mono = true)
                }
                val dis = lock != null || card.busy
                Box(Modifier.alpha(if (dis) 0.4f else 1f).clickable(enabled = !dis) { meter.cardDownload(f) }.padding(6.dp)) {
                    BenchIconView(BenchIcon.Download, Bench.yellow, size = 22.dp)
                }
                val noDelete = dis || CardProtocol.isProtected(f.name)
                Box(Modifier.padding(start = 6.dp).alpha(if (noDelete) 0.4f else 1f).clickable(enabled = !noDelete) { toDelete = f }.padding(6.dp)) {
                    BenchIconView(BenchIcon.Trash, Bench.yellow, size = 22.dp)
                }
            }
            Hairline()
        }
        SmallText(
            "Downloads and the sync go to the app's folder 121GW/card on the phone (reachable by USB file transfer); a downloaded file can be " +
                "shared with Share. The sync copies new or changed files and never deletes anything there.",
        )
        Hairline()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (meter.desk && meter.has(Feature.LEAVE_LD)) {
                BenchButton("Leave page Ld", onClick = {
                    scope.launch {
                        try {
                            meter.leaveLd()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            leaveError = e.message
                        }
                    }
                }, enabled = !card.busy)
            }
            Spacer(Modifier.weight(1f))
            BenchButton("Format card…", onClick = { formatting = true }, enabled = lock == null && meter.bootloader != "EEV")
        }
        leaveError?.let { Footnote(it, color = Bench.bad) }
    }
    toDelete?.let { f ->
        ActionSheet(
            "Delete ${f.name}?", null,
            listOf(SheetAction("Delete from the card", destructive = true) { meter.cardDelete(f); toDelete = null }),
            onDismiss = { toDelete = null },
        )
    }
    if (formatting) {
        FieldAlert(
            "Format the card?",
            "Everything on the card is erased and it is formatted as exFAT (firmware F-1.09 or newer with the two-part bootloader). Type FORMAT to go on.",
            "Type FORMAT", formatWord, { formatWord = it }, "Format", true,
            onConfirm = { meter.cardFormat(formatWord); formatWord = ""; formatting = false },
            onCancel = { formatWord = ""; formatting = false },
        )
    }
}

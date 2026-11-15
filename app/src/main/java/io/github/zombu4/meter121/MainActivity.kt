// The one activity (ports the SwiftUI app entry of Meter121App.swift): it shows RootView and does what only an activity
// can for the pages (AppActions): the runtime permission requests with their explanations (Bluetooth "Nearby devices",
// the notification of the foreground service, the microphone for voice notes), the Android share sheet through the
// FileProvider, the document picker for a firmware file of the user's own, and web links.

package io.github.zombu4.meter121

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.github.zombu4.meter121.model.MeterController
import io.github.zombu4.meter121.views.AppActions
import io.github.zombu4.meter121.views.Bench
import io.github.zombu4.meter121.views.Hairline
import io.github.zombu4.meter121.views.RootView
import io.github.zombu4.meter121.views.bench
import java.io.File

/** An explanation shown before a permission request: its title, text and what Continue does. */
private class Rationale(val title: String, val text: String, val onContinue: () -> Unit, val onCancel: () -> Unit)

class MainActivity : ComponentActivity(), AppActions {
    private lateinit var meter: MeterController

    private var rationale by mutableStateOf<Rationale?>(null)
    private var bluetoothGranted: (() -> Unit)? = null
    private var bluetoothRefused: (() -> Unit)? = null
    private var micDone: ((Boolean) -> Unit)? = null
    private var pickDone: ((String, ByteArray?) -> Unit)? = null

    private val bluetoothRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        meter.link.permissionsChanged()
        val ok = bluetoothGranted
        val no = bluetoothRefused
        bluetoothGranted = null
        bluetoothRefused = null
        if (bluetoothOk()) ok?.invoke() else no?.invoke()
    }
    private val micRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val d = micDone
        micDone = null
        d?.invoke(granted)
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val d = pickDone
        pickDone = null
        if (d != null) {
            if (uri == null) return@registerForActivityResult
            val name = displayName(uri)
            d(name, readLimited(uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        meter = (application as MeterApplication).meter
        setContent {
            RootView(meter, this) { rationale?.let { RationaleDialog(it) } }
        }
    }

    // MARK: AppActions

    private fun bluetoothPermissions(): List<String> {
        val l = arrayListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS)
        return l
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothOk() = granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)

    /** The link names a missing permission itself, so Connect goes on even when the request is refused. */
    override fun connect(address: String?) = withBluetooth({ meter.connect(address) }, { meter.connect(address) })

    override fun ensureBluetooth(done: () -> Unit) = withBluetooth(done, {})

    private fun withBluetooth(onGranted: () -> Unit, onRefused: () -> Unit) {
        val needed = bluetoothPermissions().filter { !granted(it) }
        if (bluetoothOk()) {                      // a refused notification permission is not asked for again at every connect
            onGranted()
            return
        }
        bluetoothGranted = onGranted
        bluetoothRefused = onRefused
        rationale = Rationale(
            "Nearby devices",
            "121GW Companion talks to your meter over Bluetooth, so Android asks for the permission \"Nearby devices\". " +
                "The app uses it only to find and connect to the meter; it does not use your location. " +
                "It also asks to show a notification, which Android requires while the app stays connected to the meter or " +
                "records in the background.",
            onContinue = {
                rationale = null
                bluetoothRequest.launch(needed.toTypedArray())
            },
            onCancel = {
                rationale = null
                bluetoothGranted = null
                bluetoothRefused = null
                onRefused()
            },
        )
    }

    override fun hasMicrophone(): Boolean = granted(Manifest.permission.RECORD_AUDIO)

    override fun requestMicrophone(done: (Boolean) -> Unit) {
        if (hasMicrophone()) {
            done(true)
            return
        }
        micDone = done
        rationale = Rationale(
            "Microphone for voice notes",
            "Voice notes turn what you say while recording into text for the \"note\" column. The recognition runs on this phone " +
                "(Android's on-device speech recognition); no audio is kept and nothing is sent anywhere.",
            onContinue = {
                rationale = null
                micRequest.launch(Manifest.permission.RECORD_AUDIO)
            },
            onCancel = {
                rationale = null
                val d = micDone
                micDone = null
                d?.invoke(false)
            },
        )
    }

    override fun share(file: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, file.name))
        } catch (e: Exception) {
            meter.event("share: ${e.message}")
        }
    }

    override fun pickFile(done: (String, ByteArray?) -> Unit) {
        pickDone = done
        picker.launch(arrayOf("*/*"))
    }

    override fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            meter.event("link: ${e.message}")
        }
    }

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        } catch (_: Exception) {
            // the provider has no name: the last path segment does
        }
        return uri.lastPathSegment ?: "file"
    }

    /** The first MAX_PICK bytes of the file (a longer file is refused by the caller, which sees more than its limit). */
    private fun readLimited(uri: Uri): ByteArray? = try {
        contentResolver.openInputStream(uri)?.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (out.size() <= MAX_PICK) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val MAX_PICK = 400_000
    }
}

/** The explanation before a permission request, in the look of the app's alerts. */
@androidx.compose.runtime.Composable
private fun RationaleDialog(r: Rationale) {
    val c = bench()
    val panel = if (c.dark) Color(0.17f, 0.17f, 0.18f) else Color(0.97f, 0.97f, 0.97f)
    run {
        Dialog(onDismissRequest = r.onCancel) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(panel)) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = c.ink, textAlign = TextAlign.Center)
                    Text(r.text, fontSize = 14.sp, color = c.ink)
                }
                Hairline()
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(
                        Modifier.weight(1f).heightIn(min = 44.dp).clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = r.onCancel),
                        contentAlignment = Alignment.Center,
                    ) { Text("Not now", fontSize = 17.sp, color = Bench.yellow) }
                    Box(Modifier.width(0.5.dp).fillMaxHeight().background(c.hairline))
                    Box(
                        Modifier.weight(1f).heightIn(min = 44.dp).clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = r.onContinue),
                        contentAlignment = Alignment.Center,
                    ) { Text("Continue", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Bench.yellow) }
                }
            }
        }
    }
}

// Bluetooth LE link to a 121GW: scan, connect, receive frames, send bytes, reconnect (ports Link/MeterLink.swift, which
// is CoreBluetooth; this is android.bluetooth, companion link.py).
//
// The meter's Bluetooth module carries the USART2 byte stream on one characteristic: notifications bring the meter's
// bytes, writes (with response) deliver bytes to it.  Everything here runs on the main thread (the GATT callbacks are
// posted to it; the data rate is at most a few hundred bytes a second), so the controller reads and calls it without
// locks.
//
// States: idle, scanning, connecting, connected, lost (the meter went away, e.g. auto power-off; the link searches again
// by itself while `want` is set).  The meter accepts one connection at a time: no other Bluetooth app may hold it.
//
// Differences from the iPhone code, all forced by the platform: the meter is identified by its Bluetooth address (iOS
// hides it behind a per-phone UUID); the ATT MTU is requested (247) and read from the callback (iOS negotiates by
// itself and reports it through maximumWriteValueLength); the notification is switched on by writing the CCCD descriptor;
// the permission state is checked by hand (iOS reports it as the central manager's state).

package io.github.zombu4.meter121.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import io.github.zombu4.meter121.kit.Frame
import io.github.zombu4.meter121.kit.FrameKind
import io.github.zombu4.meter121.kit.Link2Decoder
import io.github.zombu4.meter121.kit.Reassembler
import io.github.zombu4.meter121.kit.addingTimeInterval
import io.github.zombu4.meter121.kit.timeIntervalSince
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class LinkState(val rawValue: String) {
    IDLE("idle"), SCANNING("scanning"), CONNECTING("connecting"), CONNECTED("connected"), LOST("lost")
}

/** A meter heard in a search: its Bluetooth address (the id the app remembers), its name and the signal. */
data class FoundMeter(val id: String, val name: String, val rssi: Int)

/** One disconnect: when, whether the user asked for it, and why. */
data class DisconnectRecord(val time: Instant, val byUser: Boolean, val why: String)

/** The signal at a discovery: the number of the connection and the dBm. */
data class RssiRecord(val connection: Int, val dbm: Int?)

class LinkStatistics {
    var notifications = 0
    val sizes = intArrayOf(0, 0, 0, 0)                  // 1..20, 21..64, 65..244, larger
    val gaps = ArrayList<Double>()                     // seconds between notifications of one connection (last 4000)
    var writes = 0
    var writeErrors = 0
    var lastWriteError: Pair<Instant, String>? = null
    val writeTimes = ArrayList<Double>()
    val rssi = ArrayList<RssiRecord>()                 // (connection number, dBm) at discovery
    var connections = 0
    var mtu: Int? = null                               // only a value the Bluetooth stack reported; null = unknown
    var mtuSource = ""                                 // how mtu was obtained (or why it is unknown), for the report
    val disconnects = ArrayList<DisconnectRecord>()
    var disconnectCount = 0

    companion object {
        const val KEEP = 4000

        /** The q-quantile (0..1) of the values by the nearest-rank rule, or null for an empty list. */
        fun percentile(v: List<Double>, q: Double): Double? {
            if (v.isEmpty()) return null
            val s = v.sorted()
            return s[min(s.size - 1, max(0, ceil(q * s.size).toInt() - 1))]
        }
    }
}

sealed class LinkError(message: String) : Exception(message) {
    object NotConnected : LinkError("not connected to a meter")
    class WriteFailed(why: String) : LinkError("write failed: $why")
    object Timeout : LinkError("the write was not confirmed in time")
    object Cancelled : LinkError("the write was cancelled (the connection went away)")
}

@SuppressLint("MissingPermission")   // every call is guarded by hasPermissions()
class MeterLink(private val context: Context) {
    // the observable state the pages draw
    var state by mutableStateOf(LinkState.IDLE)
        private set
    var detail by mutableStateOf("")
        private set
    var found by mutableStateOf<List<FoundMeter>>(emptyList())
        private set
    var deviceName by mutableStateOf<String?>(null)
        private set
    var browsing by mutableStateOf(false)
        private set

    /** Every checked frame, with the time it was received (link 2 readings: the time the meter took them). */
    var onFrame: ((Frame, Instant) -> Unit)? = null
    var onState: ((LinkState, String) -> Unit)? = null

    var want = false
        private set
    var address: String? = null                         // the meter chosen; null = the first one heard
    var quickRetryWanted = false                        // while waiting for the bootloader's update mode
    var deviceID: String? = null
        private set
    var lastWrite: Instant = Instant.EPOCH
        private set
    var rxBytes = 0
        private set
    val stats = LinkStatistics()

    var reassembler = Reassembler()
        private set
    var link2 = Link2Decoder()
        private set

    /** True once the controller asked for link 2: only then do the bytes pass the decoder. */
    var link2Expected = false
    private var l2Idle: Job? = null
    private var lastNotification: Instant? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    private var gatt: BluetoothGatt? = null
    private var gattConnected = false                   // onConnectionStateChange reported CONNECTED for this gatt
    private var dataChar: BluetoothGattCharacteristic? = null
    private var mtuWait: Job? = null
    private var pendingMtu: Int? = null                 // MTU of the connection being set up: null until the stack reports one
    private var pendingMtuSource = ""
    private var lastScanStart: Instant? = null          // Android refuses more than 5 scan starts in 30 s: cycles stay >= MIN_SCAN_CYCLE
    private var scanning = false
    private var scanTimer: Job? = null
    private var retry: Job? = null
    private var lostOnce = false
    private var misses = 0
    private var browseWanted = false

    // one write with response at a time; each bounded by WRITE_WAIT
    private class PendingWrite(val data: ByteArray, val started: Instant, val done: CompletableDeferred<Unit>)
    private val writeQueue = ArrayDeque<Pair<ByteArray, CompletableDeferred<Unit>>>()
    private var inFlight: PendingWrite? = null
    private var writeTimer: Job? = null

    /** The Bluetooth switch of the phone: the state change starts a waiting search (CBCentralManager's state update). */
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            bluetoothChanged()
        }
    }

    init {
        ContextCompat.registerReceiver(
            context, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    val mtu: Int? get() = stats.mtu

    // MARK: interface

    fun connect(id: String? = null) {
        address = id
        want = true
        endConnection()
        start()
    }

    fun disconnect() {
        val was = state
        want = false
        endConnection()
        if (was == LinkState.CONNECTED) recordDisconnect("disconnected by the user", user = true)
        set(LinkState.IDLE)
    }

    /** Write bytes to the meter (with response); throws when not connected, when the write fails or is not confirmed. */
    suspend fun send(bytes: ByteArray) = withContext(Dispatchers.Main.immediate) {
        if (state != LinkState.CONNECTED || gatt == null || dataChar == null) throw LinkError.NotConnected
        val done = CompletableDeferred<Unit>()
        writeQueue.addLast(bytes.copyOf() to done)
        pumpWrites()
        done.await()
    }

    fun damaged(): List<Pair<Int, ByteArray>> = reassembler.damaged()

    /** Search without connecting (the meter chooser): fills `found` for SCAN_SECONDS; started when Bluetooth is on. */
    fun browse() {
        if (state != LinkState.IDLE) return
        found = emptyList()
        browsing = true
        if (!bluetoothReady()) {
            browseWanted = true                              // the Bluetooth state change starts it
            return
        }
        browseWanted = false
        startScan()
        scanTimer?.cancel()
        scanTimer = after(SCAN_SECONDS) {
            browsing = false
            if (state == LinkState.IDLE && scanning) stopScan()
        }
    }

    // MARK: connection

    private fun set(s: LinkState, d: String = "") {
        state = s
        detail = d
        onState?.invoke(s, d)
    }

    /** True when the Bluetooth permissions are granted and the phone's Bluetooth is on. */
    private fun bluetoothReady(): Boolean = hasPermissions() && adapter?.isEnabled == true

    private fun hasPermissions(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothText(): String = when {
        adapter == null -> "this device has no Bluetooth LE"
        !hasPermissions() -> "this app may not use Bluetooth: allow Nearby devices in Settings > Apps > 121GW Companion > Permissions"
        !adapter.isEnabled -> "Bluetooth of the phone is off (searching again when it is on)"
        else -> "waiting for Bluetooth"
    }

    private fun bluetoothChanged() {
        if (bluetoothReady()) {
            if (want && gatt == null) start()
            if (browseWanted && !want) browse()
        } else if (want) {
            closeGatt()
            failWrites(LinkError.NotConnected)
            set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, bluetoothText())
        }
    }

    /** The user answered the permission request: a waiting connect or search goes on. */
    fun permissionsChanged() = bluetoothChanged()

    private fun start() {
        if (!want) return
        if (!bluetoothReady()) {
            set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, bluetoothText())
            return                                           // the Bluetooth state change starts again
        }
        set(LinkState.SCANNING, "looking for the meter" + if (lostOnce) " again" else "")
        found = emptyList()
        scanTimer?.cancel()                                  // never two timers: the old one would stop the new search early
        val last = lastScanStart
        val wait = if (last == null) 0.0 else MIN_SCAN_CYCLE - Instant.now().timeIntervalSince(last)
        if (wait > 0) {
            scanTimer = after(wait) { start() }              // too soon after the last scan start: wait out the rest of the cycle
            return
        }
        startScan()
        scanTimer = after(SCAN_SECONDS) { scanTimedOut() }
    }

    private fun scanTimedOut() {
        if (!want || !(state == LinkState.SCANNING || state == LinkState.LOST) || gatt != null) return
        stopScan()
        misses += 1
        val text = if (quickRetryWanted) "the meter is restarting into its update mode; looking for it" else NOT_FOUND
        set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, text)
        schedule { start() }
    }

    private fun schedule(f: () -> Unit) {
        retry?.cancel()
        retry = after(if (quickRetryWanted) QUICK_RETRY else RETRY_SECONDS, f)
    }

    /** Run `f` on the main thread after `seconds`, unless the returned job is cancelled first. */
    private fun after(seconds: Double, f: () -> Unit): Job = scope.launch {
        delay((seconds * 1000).toLong())
        f()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = discovered(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach { discovered(it) } }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            if (want && gatt == null) {
                set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, "the search could not start (Bluetooth error $errorCode)")
            }
            browsing = false
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) stopScan()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        lastScanStart = Instant.now()
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // Bluetooth was switched off meanwhile: the scan is gone with it
        }
    }

    /** Unsubscribe, then cancel the connection, so no half-open connection keeps the meter from advertising. */
    private fun endConnection() {
        scanTimer?.cancel()
        retry?.cancel()
        stopScan()
        closeGatt()
        failWrites(LinkError.Cancelled)
    }

    /** Ends the GATT connection politely (disconnect, then close when Android reports it) and forgets it. */
    private fun closeGatt() {
        mtuWait?.cancel()
        val g = gatt
        val subscribed = gattConnected
        gatt = null
        dataChar = null
        gattConnected = false
        if (g != null) {
            // switch the notification off at the meter (CCCD 0, as setNotifyValue(false) does on iOS), then disconnect
            var cccdOff = false
            if (subscribed) {
                try {
                    val c = dataCharOf(g)
                    val d = c?.getDescriptor(CCCD)
                    if (c != null && d != null) {
                        g.setCharacteristicNotification(c, false)
                        cccdOff = if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(d, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
                        } else {
                            @Suppress("DEPRECATION") run {
                                d.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                                g.writeDescriptor(d)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // the stack is already gone
                }
            }
            // the descriptor write goes out first; the disconnect follows once it had time to be sent
            main.postDelayed({
                try { g.disconnect() } catch (_: Exception) { }
                main.postDelayed({ try { g.close() } catch (_: Exception) { } }, CLOSE_DELAY_MS)
            }, if (cccdOff) CCCD_OFF_DELAY_MS else 0L)
        }
    }

    private fun dataCharOf(g: BluetoothGatt): BluetoothGattCharacteristic? = g.getService(SERVICE)?.getCharacteristic(CHARACTERISTIC)

    private fun recordDisconnect(why: String, user: Boolean) {
        stats.disconnectCount += 1
        stats.disconnects.add(DisconnectRecord(Instant.now(), user, why))
        if (stats.disconnects.size > 50) stats.disconnects.removeAt(0)
        lastNotification = null
    }

    // MARK: discovery

    private fun discovered(r: ScanResult) {
        val dev = r.device
        val name = dev.name ?: r.scanRecord?.deviceName ?: "121GW"
        val id = dev.address
        val i = found.indexOfFirst { it.id == id }
        found = if (i >= 0) found.toMutableList().also { it[i] = it[i].copy(rssi = r.rssi) } else found + FoundMeter(id, name, r.rssi)
        if (!want || gatt != null || !(address == null || address == id)) return
        scanTimer?.cancel()
        stopScan()
        misses = 0
        stats.rssi.add(RssiRecord(stats.connections + 1, r.rssi))
        deviceName = name
        set(LinkState.CONNECTING, name)
        gattConnected = false
        gatt = dev.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    // MARK: GATT callbacks (binder threads: each posts to the main thread)

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post { connectionState(g, status, newState) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { mtuChanged(g, mtu, status) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post { servicesDiscovered(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { descriptorWritten(g, d, status) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { characteristicWritten(g, status) }
        }

        // API 33 and newer deliver the value here; older ones through the deprecated overload below
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val t = Instant.now()
            main.post { notified(g, c, value, t) }
        }

        @Deprecated("the API 33 overload carries the value")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION") val value = c.value ?: return
            val t = Instant.now()
            main.post { notified(g, c, value.copyOf(), t) }
        }
    }

    private fun connectionState(g: BluetoothGatt, status: Int, newState: Int) {
        if (g !== gatt) {
            // a connection this link already let go of: close it when Android reports it gone
            if (newState == BluetoothProfile.STATE_DISCONNECTED) try { g.close() } catch (_: Exception) { }
            return
        }
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            gattConnected = true
            pendingMtu = null
            pendingMtuSource = ""
            // the BGM220S answers 247, the old BLE112 module reports 23; an answer that never comes leaves the MTU unknown
            if (g.requestMtu(MTU_REQUEST)) {
                mtuWait = after(MTU_WAIT) {
                    pendingMtuSource = "unknown: the stack gave no MTU within ${MTU_WAIT.toInt()} s"
                    discoverServices(g)
                }
            } else {
                pendingMtuSource = "unknown: the stack refused the MTU request"
                discoverServices(g)
            }
            return
        }
        if (newState != BluetoothProfile.STATE_DISCONNECTED) return
        val wasConnected = state == LinkState.CONNECTED
        val everConnected = gattConnected
        mtuWait?.cancel()
        gatt = null
        dataChar = null
        gattConnected = false
        main.postDelayed({ try { g.close() } catch (_: Exception) { } }, 0)
        failWrites(LinkError.Cancelled)
        if (!everConnected && state == LinkState.CONNECTING) {
            // never connected (didFailToConnect)
            set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, "connecting failed: Bluetooth status $status")
            schedule { start() }
            return
        }
        if (wasConnected) {
            var why = "the Bluetooth stack reported the connection as gone"
            if (status != 0) why += " (status $status)"
            stats.lastWriteError?.let { if (Instant.now().timeIntervalSince(it.first) <= 5) why += "; last write error: ${it.second}" }
            recordDisconnect(why, user = false)
            lostOnce = true
        }
        if (want) {
            set(LinkState.LOST, "the meter went away (auto power-off or out of range); looking for it again")
            schedule { start() }
        }
    }

    private fun mtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        if (g !== gatt) return
        mtuWait?.cancel()
        val ok = status == BluetoothGatt.GATT_SUCCESS
        if (state == LinkState.CONNECTED) {
            // a late answer, after the link is up: only the number changes, the services are not discovered again
            if (ok) {
                stats.mtu = mtu
                stats.mtuSource = "reported by the stack after the connection was up"
            }
            return
        }
        if (ok) {
            pendingMtu = mtu
            pendingMtuSource = "reported by the stack"
        } else {
            pendingMtu = null
            pendingMtuSource = "unknown: the MTU request failed (Bluetooth status $status)"
        }
        discoverServices(g)                                  // does nothing when the discovery already started
    }

    private var discovering: BluetoothGatt? = null           // the connection whose discovery was started (once per connection)

    private fun discoverServices(g: BluetoothGatt) {
        if (g !== gatt || discovering === g) return
        discovering = g
        g.discoverServices()
    }

    private fun servicesDiscovered(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        val c = if (status == BluetoothGatt.GATT_SUCCESS) dataCharOf(g) else null
        if (c == null) {
            g.disconnect()                                   // no meter service: let go (the disconnect callback follows)
            return
        }
        dataChar = c
        val d = c.getDescriptor(CCCD)
        if (!g.setCharacteristicNotification(c, true) || d == null) {
            set(LinkState.SCANNING, "subscribing failed: the meter's characteristic has no notifications")
            g.disconnect()
            return
        }
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") run {
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
        }
        if (!ok) {
            set(LinkState.SCANNING, "subscribing failed: the descriptor could not be written")
            g.disconnect()
        }
    }

    private fun descriptorWritten(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
        if (g !== gatt || d.uuid != CCCD || state != LinkState.CONNECTING) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            set(LinkState.SCANNING, "subscribing failed: status $status")
            g.disconnect()
            return
        }
        reassembler = Reassembler()
        link2 = Link2Decoder()
        link2Expected = false
        rxBytes = 0
        lastNotification = null
        deviceID = g.device.address
        // ATT MTU as the callback reported it (the old BLE112 gives 23, the BGM220S 247); unknown stays unknown
        stats.mtu = pendingMtu
        stats.mtuSource = pendingMtuSource
        stats.connections += 1
        set(LinkState.CONNECTED, deviceName ?: "121GW")
    }

    private fun notified(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, t: Instant) {
        if (g !== gatt || c.uuid != CHARACTERISTIC || value.isEmpty()) return
        received(value, t)
    }

    private fun characteristicWritten(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        finishWrite(if (status == BluetoothGatt.GATT_SUCCESS) null else LinkError.WriteFailed("Bluetooth status $status"))
    }

    // MARK: receive

    private fun received(chunk: ByteArray, t: Instant) {
        stats.notifications += 1
        val n = chunk.size
        stats.sizes[if (n <= 20) 0 else if (n <= 64) 1 else if (n <= 244) 2 else 3] += 1
        lastNotification?.let {
            stats.gaps.add(t.timeIntervalSince(it))
            if (stats.gaps.size > LinkStatistics.KEEP) stats.gaps.subList(0, stats.gaps.size - LinkStatistics.KEEP).clear()
        }
        lastNotification = t
        rxBytes += n
        l2Idle?.cancel()
        l2Idle = null
        if (!link2Expected) {
            deliver(chunk, t)
            return
        }
        val decoder = link2
        val r = decoder.feed(chunk)
        for ((frame, age) in r.readings) onFrame?.invoke(Frame(FrameKind.STATUS, frame), t.addingTimeInterval(-age))
        deliver(r.plain, t)
        if (!decoder.locked && decoder.buffer.isNotEmpty()) {
            l2Idle = after(L2_IDLE_FLUSH) {
                if (link2 === decoder) deliver(decoder.flush(), Instant.now())
            }
        }
    }

    private fun deliver(plain: ByteArray, t: Instant) {
        if (plain.isEmpty()) return
        for (f in reassembler.feed(plain)) onFrame?.invoke(f, t)
    }

    // MARK: writes

    private fun pumpWrites() {
        if (inFlight != null || writeQueue.isEmpty()) return
        val g = gatt
        val c = dataChar
        if (g == null || c == null || state != LinkState.CONNECTED) {
            failWrites(LinkError.NotConnected)
            return
        }
        val (data, done) = writeQueue.removeFirst()
        inFlight = PendingWrite(data, Instant.now(), done)
        lastWrite = Instant.now()
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = data
                g.writeCharacteristic(c)
            }
        }
        if (!started) {
            finishWrite(LinkError.WriteFailed("the Bluetooth stack refused the write"))
            return
        }
        writeTimer = after(WRITE_WAIT) { finishWrite(LinkError.Timeout) }
    }

    private fun finishWrite(error: LinkError?) {
        writeTimer?.cancel()
        writeTimer = null
        val w = inFlight ?: return
        inFlight = null
        if (error != null) {
            stats.writeErrors += 1
            stats.lastWriteError = Instant.now() to (error.message ?: "")
            w.done.completeExceptionally(error)
            val g = gatt
            if (error === LinkError.Timeout && g != null) {
                // a write not confirmed in time: a late confirmation would complete the next write, so the
                // connection is ended (the disconnect callback searches the meter again while it is wanted)
                failWrites(LinkError.Cancelled)
                g.disconnect()
                return
            }
        } else {
            stats.writes += 1
            stats.writeTimes.add(Instant.now().timeIntervalSince(w.started))
            if (stats.writeTimes.size > LinkStatistics.KEEP) stats.writeTimes.removeAt(0)
            w.done.complete(Unit)
        }
        pumpWrites()
    }

    private fun failWrites(e: LinkError) {
        writeTimer?.cancel()
        writeTimer = null
        inFlight?.let {
            inFlight = null
            it.done.completeExceptionally(e)
        }
        val q = ArrayList(writeQueue)
        writeQueue.clear()
        for ((_, c) in q) c.completeExceptionally(e)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0bd51666-e7cb-469b-8e4d-2742f1ba77cc")
        val CHARACTERISTIC: UUID = UUID.fromString("e7add780-b042-4876-aae1-112855353cc1")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val SCAN_SECONDS = 6.0
        const val WRITE_WAIT = 5.0
        const val RETRY_SECONDS = 3.0
        const val QUICK_RETRY = 0.5
        const val MIN_SCAN_CYCLE = 7.0          // seconds between scan starts (Android allows 5 starts per 30 s)
        const val L2_IDLE_FLUSH = 0.5
        const val NOT_FOUND = "no 121GW found: meter on, Bluetooth on (long PEAK), other Bluetooth apps closed?"
        private const val MTU_REQUEST = 247
        private const val MTU_WAIT = 3.0            // seconds to wait for the MTU answer of a module that does not give one
        private const val CCCD_OFF_DELAY_MS = 250L // time for the "notifications off" write to go out before the disconnect
        private const val CLOSE_DELAY_MS = 1500L    // Android needs a moment to send the disconnect before close()
    }
}

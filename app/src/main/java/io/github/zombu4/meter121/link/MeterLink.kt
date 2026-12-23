// Bluetooth LE link to a 121GW: scan, connect, receive frames, send bytes, reconnect (ports Link/MeterLink.swift, which
// is CoreBluetooth; this is android.bluetooth, companion link.py).
//
// The meter's Bluetooth module carries the USART2 byte stream on one characteristic: notifications bring the meter's
// bytes, writes (with response) deliver bytes to it.  Everything here runs on the main thread (the GATT callbacks are
// posted to it; the data rate is at most a few thousand bytes a second), so the controller reads and calls it without
// locks.
//
// Our module firmware has a second service: its state and settings characteristics are read and written here (readOwn,
// writeOwn), in the same queue as the meter's bytes, because Android runs one GATT operation at a time.
//
// States: idle, scanning, connecting, connected, lost (the meter went away, e.g. auto power-off; the link searches again
// by itself while `want` is set).  The meter accepts one connection at a time: no other Bluetooth app may hold it.
//
// Our own firmware of the old module (BluetoothModule.OWN, known by a service only it has) loses no write: packets go to it
// in writes without response; only the last piece is confirmed, and none with confirm = false.
//
// Writes follow the characteristic's properties (WRITE: with response as the iPhone code does; only WRITE_NO_RESPONSE:
// without response, paced), are cut to the ATT payload (MTU - 3, 20 bytes while the MTU is unknown), and the connection
// attempt is repeated after the status codes Android gives for a first attempt that went wrong (133, 8, 62).  Every GATT
// call and callback goes into GattLog, which the diagnosis report prints (section "[bluetooth diagnosis]").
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
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import io.github.zombu4.meter121.kit.BluetoothModule
import io.github.zombu4.meter121.kit.Frame
import io.github.zombu4.meter121.kit.FrameKind
import io.github.zombu4.meter121.kit.Link2Block
import io.github.zombu4.meter121.kit.Link2Decoder
import io.github.zombu4.meter121.kit.Module
import io.github.zombu4.meter121.kit.Reassembler
import io.github.zombu4.meter121.kit.addingTimeInterval
import io.github.zombu4.meter121.kit.nowSeconds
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
    var ownModule = false                              // the last connection's module has BluetoothModule.ownService
    var moduleVersion: String? = null                  // our module's version (BluetoothModule.moduleVersion), null: not read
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
    /** A read or write of a characteristic of our module's service that the module answered with an ATT error. */
    class AttRefused(val code: Int) : LinkError(String.format(java.util.Locale.ROOT, "refused with ATT error 0x%02X", code))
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
    @Volatile var rxBytes = 0
        private set
    /** Status frames of this connection that came plain (not in link 2 blocks): the meter's link 2 is off while they
     *  come (MeterController.link2Request, P7). */
    var plainStatus = 0
        private set
    val stats = LinkStatistics()

    var reassembler = Reassembler()
        private set
    var link2 = Link2Decoder()
        private set

    /**
     * True while the bytes pass the decoder: at every connection (the meter keeps link 2 over a Bluetooth disconnect,
     * firmware IMP-62) until the controller sees a plain answer to the version question, and again once it switches
     * link 2 on.
     */
    var link2Expected = false
        set(v) {
            if (v == field) return
            field = v
            l2Part?.cancel()                       // E1h: a watch over bytes of the other kind ends here
            l2Part = null
            link2.clearPartStale()
        }
    private var l2Idle: Job? = null
    /** E1h: marks the part of a block the decoder holds as partial once the meter has been quiet Link2Block.quiet. */
    private var l2Part: Job? = null
    /** E1h: when the last notification arrived (kit nowSeconds), read by l2Damage. */
    private var lastRx = 0.0
    private var lastNotification: Instant? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    private var gatt: BluetoothGatt? = null
    private var gattConnected = false                   // onConnectionStateChange reported CONNECTED for this gatt
    private var dataChar: BluetoothGattCharacteristic? = null
    private var mtuWait: Job? = null
    private var mtuDelay: Job? = null                   // the pause between STATE_CONNECTED and the MTU request
    private var reconnect: Job? = null                  // the 1 s pause before the next connection try after status 133 / 8 / 62
    private var meterDevice: BluetoothDevice? = null    // the meter of the current attempt (retries connect to the same device)
    private var meterRssi: Int? = null
    private var connectTries = 0                        // retries made after status 133 / 8 / 62 in this attempt
    private var connectedAt = 0L                        // SystemClock.elapsedRealtime() when the link became CONNECTED
    private var linkWrites = 0                          // writes confirmed on this connection
    private var staleWrites = 0                         // timed-out writes whose confirmation may still arrive (the link was kept)
    private var staleTimer: Job? = null
    private var cccdValue = ByteArray(0)                // the value of the last descriptor write (the callback does not carry it)

    /** What the diagnosis report shows about the Bluetooth connection (see GattLog). */
    val gattLog = GattLog()
    private var pendingMtu: Int? = null                 // MTU of the connection being set up: null until the stack reports one
    private var pendingMtuSource = ""
    private var lastScanStart: Instant? = null          // Android refuses more than 5 scan starts in 30 s: cycles stay >= MIN_SCAN_CYCLE
    private var scanning = false
    private var scanTimer: Job? = null
    private var retry: Job? = null
    private var lostOnce = false
    private var misses = 0
    private var browseWanted = false

    // one write at a time; each bounded by WRITE_WAIT.  A packet is cut into writes of at most the ATT payload: `offset` is
    // how much of it was handed to the stack, `final` marks the write that carries its last byte.
    // [own]: a characteristic of our module's service (read or written whole), null = bytes for the meter; [value]: what
    // a read of it returned
    private class QueuedWrite(
        val data: ByteArray, var offset: Int, val confirm: Boolean, val done: CompletableDeferred<Unit>,
        val own: UUID? = null, val read: Boolean = false,
    ) {
        var value = ByteArray(0)
    }
    private class PendingWrite(
        val data: ByteArray, val started: Instant, val done: CompletableDeferred<Unit>, val final: Boolean, val paced: Boolean,
        val fast: Boolean, val own: QueuedWrite? = null,
    )
    private var staleRead = false                       // the unconfirmed operation that timed out was a read
    private val writeQueue = ArrayDeque<QueuedWrite>()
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

    /** The Bluetooth module of this connection; null when the phone gave no MTU. */
    val module: BluetoothModule? get() = BluetoothModule.of(stats.mtu, stats.ownModule)

    /** Our own module firmware, whose data characteristic takes writes without response. */
    val fastWrite: Boolean
        get() = stats.ownModule && ((dataChar?.properties ?: 0) and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

    // MARK: interface

    fun connect(id: String? = null) {
        address = id
        want = true
        connectTries = 0
        gattLog.clear()                                      // the user starts a new search: the previous connection's events go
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

    /** Write bytes to the meter; throws when not connected, when the write fails or is not confirmed.  [confirm] = false
     *  (only with fastWrite, else as true): returns when the phone has taken the bytes. */
    suspend fun send(bytes: ByteArray, confirm: Boolean = true) = withContext(Dispatchers.Main.immediate) {
        if (state != LinkState.CONNECTED || gatt == null || dataChar == null) throw LinkError.NotConnected
        val done = CompletableDeferred<Unit>()
        writeQueue.addLast(QueuedWrite(bytes.copyOf(), 0, confirm, done))
        pumpWrites()
        done.await()
    }

    /** Read a characteristic of our module firmware's own service; throws when not connected, when the module has no
     *  such characteristic, when it refuses (LinkError.AttRefused) or does not answer in time. */
    suspend fun readOwn(uuid: UUID): ByteArray = ownRequest(uuid, ByteArray(0), read = true)

    /** Write a characteristic of our module's own service with response (the module answers an ATT error for a value it
     *  refuses: LinkError.AttRefused).  A value longer than one write goes as a long write of the Bluetooth stack. */
    suspend fun writeOwn(uuid: UUID, data: ByteArray) {
        ownRequest(uuid, data, read = false)
    }

    private suspend fun ownRequest(uuid: UUID, data: ByteArray, read: Boolean): ByteArray = withContext(Dispatchers.Main.immediate) {
        if (state != LinkState.CONNECTED || gatt == null) throw LinkError.NotConnected
        val item = QueuedWrite(data.copyOf(), 0, true, CompletableDeferred(), uuid, read)
        writeQueue.addLast(item)
        pumpWrites()
        item.done.await()
        item.value
    }

    fun damaged(): List<Pair<Int, ByteArray>> = reassembler.damaged()

    /** The lines of the report's section "[bluetooth diagnosis]": the phone, its adapter, the permissions, the meter and the GATT event log. */
    fun diagnosisLines(): List<String> = GattLog.phoneLines(context, adapter, meterDevice, meterRssi) + gattLog.lines()

    /** Search without connecting (the meter chooser): fills `found` for SCAN_SECONDS; started when Bluetooth is on. */
    fun browse() {
        if (state != LinkState.IDLE) return
        gattLog.clear()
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
        mtuDelay?.cancel()
        reconnect?.cancel()
        staleTimer?.cancel()
        staleWrites = 0
        staleRead = false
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
                        gattLog.add("setCharacteristicNotification(false) returned ${g.setCharacteristicNotification(c, false)}")
                        cccdOff = writeCccd(g, d, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                    }
                } catch (_: Exception) {
                    // the stack is already gone
                }
            }
            // the descriptor write goes out first; the disconnect follows once it had time to be sent
            main.postDelayed({
                gattDisconnect(g, "the link let go of the connection")
                main.postDelayed({ gattClose(g, "after the disconnect") }, CLOSE_DELAY_MS)
            }, if (cccdOff) CCCD_OFF_DELAY_MS else 0L)
        }
    }

    /** gatt.disconnect() with a log line saying why; the stack answers with onConnectionStateChange. */
    private fun gattDisconnect(g: BluetoothGatt, why: String) {
        gattLog.add("disconnect() called: $why")
        try { g.disconnect() } catch (_: Exception) { }
    }

    /** gatt.close() with a log line saying why; it frees the client interface the stack holds for this connection. */
    private fun gattClose(g: BluetoothGatt, why: String) {
        gattLog.add("close() called: $why")
        try { g.close() } catch (_: Exception) { }
    }

    /**
     * Writes a value to a descriptor (the CCCD) and logs the call and the stack's return code; true when the stack took it.
     * The value is kept because the descriptor callback does not carry it (API 33 and newer).
     */
    private fun writeCccd(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        cccdValue = value
        val ok: Boolean
        if (Build.VERSION.SDK_INT >= 33) {
            val code = g.writeDescriptor(d, value)
            gattLog.add("writeDescriptor(CCCD, ${GattLog.hex(value)}) returned ${GattLog.returnName(code)}")
            ok = code == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") val sent = run {
                d.value = value
                g.writeDescriptor(d)
            }
            ok = sent
            gattLog.add("writeDescriptor(CCCD, ${GattLog.hex(value)}) returned $ok")
        }
        return ok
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
        meterDevice = dev
        meterRssi = r.rssi
        connectTries = 0
        gattLog.begin()
        gattLog.add("meter found by the search: signal ${r.rssi} dBm")
        set(LinkState.CONNECTING, name)
        openGatt(dev, "first try")
    }

    /**
     * Starts a GATT connection to the meter (no autoConnect: the meter is in range, it was just seen).  A null from the
     * stack (it happens when the Bluetooth service is not ready) ends the attempt like a connection that failed.
     */
    private fun openGatt(dev: BluetoothDevice, why: String) {
        gattConnected = false
        gattLog.add("connectGatt called: $why, transport LE, autoConnect false")
        val g = dev.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = g
        if (g == null) {
            gattLog.add("connectGatt returned null")
            set(if (lostOnce) LinkState.LOST else LinkState.SCANNING, "connecting failed: the Bluetooth stack gave no connection")
            schedule { start() }
        } else {
            gattLog.add("connectGatt returned a connection object")
        }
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

        // API 33 and newer deliver the value here; older ones through the deprecated overload below
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post { stateRead(g, c, value, status) }
        }

        @Deprecated("the API 33 overload carries the value")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION") val value = c.value?.copyOf() ?: ByteArray(0)
            main.post { stateRead(g, c, value, status) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { characteristicWritten(g, status) }
        }

        override fun onPhyRead(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            main.post { gattLog.add("onPhyRead: tx ${phyName(txPhy)}, rx ${phyName(rxPhy)}, status ${GattLog.statusName(status)}") }
        }

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            main.post { gattLog.add("onPhyUpdate: tx ${phyName(txPhy)}, rx ${phyName(rxPhy)}, status ${GattLog.statusName(status)}") }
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

    private fun phyName(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "coded"
        else -> "phy $phy"
    }

    private fun connectionState(g: BluetoothGatt, status: Int, newState: Int) {
        gattLog.add("onConnectionStateChange: status ${GattLog.statusName(status)}, ${GattLog.stateName(newState)}" +
            if (g !== gatt) " (a connection this app had let go of)" else "")
        if (g !== gatt) {
            // a connection this link already let go of: close it when Android reports it gone
            if (newState == BluetoothProfile.STATE_DISCONNECTED) gattClose(g, "a connection this app had let go of is reported gone")
            return
        }
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            gattConnected = true
            pendingMtu = null
            pendingMtuSource = ""
            // some phones drop the first request when it follows the connection at once: wait MTU_DELAY, then ask
            mtuDelay?.cancel()
            mtuDelay = after(MTU_DELAY) { requestMtuStep(g) }
            return
        }
        if (newState != BluetoothProfile.STATE_DISCONNECTED) return
        val wasConnected = state == LinkState.CONNECTED
        val everConnected = gattConnected
        mtuWait?.cancel()
        mtuDelay?.cancel()
        staleTimer?.cancel()
        staleWrites = 0
        staleRead = false
        gatt = null
        dataChar = null
        gattConnected = false
        failWrites(LinkError.Cancelled)
        val dev = meterDevice
        if (want && dev != null && state == LinkState.CONNECTING && status in RETRY_STATUSES && connectTries < CONNECT_RETRIES) {
            // 133 (GATT_ERROR), 8 (timeout) and 62 (failed to establish) on the first attempt are a known Android habit: the
            // attempt is closed (the stack keeps no half-open client), left alone for RECONNECT_PAUSE and made again
            connectTries += 1
            gattClose(g, "status ${GattLog.statusName(status)} while connecting; try ${connectTries + 1} of ${CONNECT_RETRIES + 1} follows")
            set(LinkState.CONNECTING, "${deviceName ?: "121GW"}: connecting again (try ${connectTries + 1} of ${CONNECT_RETRIES + 1}, Bluetooth status $status)")
            reconnect?.cancel()
            reconnect = after(RECONNECT_PAUSE) {
                if (want && gatt == null && state == LinkState.CONNECTING) openGatt(dev, "try ${connectTries + 1} of ${CONNECT_RETRIES + 1} after status $status")
            }
            return
        }
        main.post { gattClose(g, "the connection is gone") }
        if (!everConnected && state == LinkState.CONNECTING) {
            // never connected (didFailToConnect), after all the tries
            set(if (lostOnce) LinkState.LOST else LinkState.SCANNING,
                "connecting failed: Bluetooth status ${GattLog.statusName(status)}" + if (connectTries > 0) " (after ${connectTries + 1} tries)" else "")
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

    /**
     * The step MTU_DELAY after STATE_CONNECTED: the MTU request, then the request for the short connection interval
     * (CONNECTION_PRIORITY_HIGH), and a read of the PHY for the diagnosis.
     */
    private fun requestMtuStep(g: BluetoothGatt) {
        if (g !== gatt) return
        // the BGM220S answers 247, the old BLE112 module reports 23; an answer that never comes leaves the MTU unknown
        val asked = g.requestMtu(MTU_REQUEST)
        gattLog.add("requestMtu($MTU_REQUEST) returned $asked")
        gattLog.add("requestConnectionPriority(HIGH) returned ${g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)}")
        try {
            g.readPhy()
            gattLog.add("readPhy() called")
        } catch (e: Exception) {
            gattLog.add("readPhy() failed: ${e.javaClass.simpleName}")
        }
        if (asked) {
            mtuWait = after(MTU_WAIT) {
                pendingMtuSource = "unknown: the stack gave no MTU within ${MTU_WAIT.toInt()} s"
                gattLog.add("no onMtuChanged within ${MTU_WAIT.toInt()} s")
                discoverServices(g)
            }
        } else {
            pendingMtuSource = "unknown: the stack refused the MTU request"
            discoverServices(g)
        }
    }

    private fun mtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        gattLog.add("onMtuChanged: mtu $mtu, status ${GattLog.statusName(status)}")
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
        gattLog.add("discoverServices() returned ${g.discoverServices()}")
    }

    private fun servicesDiscovered(g: BluetoothGatt, status: Int) {
        gattLog.add("onServicesDiscovered: status ${GattLog.statusName(status)}, ${g.services.size} services (table below)")
        gattLog.serviceTable = GattLog.describeServices(g.services)
        if (g !== gatt) return
        val c = if (status == BluetoothGatt.GATT_SUCCESS) dataCharOf(g) else null
        if (c == null) {
            gattLog.add("the meter's service or characteristic is not in the table")
            gattDisconnect(g, "no meter service")           // no meter service: let go (the disconnect callback follows)
            return
        }
        dataChar = c
        val props = c.properties
        // the notification is switched on with the CCCD value the characteristic supports: notify first, else indicate
        val value = when {
            props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else -> null
        }
        val d = c.getDescriptor(CCCD)
        if (value == null) {
            subscribeFailed(g, "the meter's characteristic has neither notify nor indicate (properties ${GattLog.propertyNames(props)})")
            return
        }
        if (d == null) {
            subscribeFailed(g, "the meter's characteristic has no client configuration descriptor (2902)")
            return
        }
        val notifying = g.setCharacteristicNotification(c, true)
        gattLog.add("setCharacteristicNotification(true) returned $notifying")
        if (!notifying) {
            subscribeFailed(g, "the Bluetooth stack refused to register for notifications")
            return
        }
        if (!writeCccd(g, d, value)) subscribeFailed(g, "the descriptor could not be written")
    }

    private fun subscribeFailed(g: BluetoothGatt, why: String) {
        gattLog.add("subscribing failed: $why")
        set(LinkState.SCANNING, "subscribing failed: $why")
        gattDisconnect(g, "subscribing failed")
    }

    private fun descriptorWritten(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
        gattLog.add("onDescriptorWrite: ${d.uuid}, status ${GattLog.statusName(status)}, value written ${GattLog.hex(cccdValue)}")
        if (g !== gatt || d.uuid != CCCD || state != LinkState.CONNECTING) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            subscribeFailed(g, "status $status")
            return
        }
        reassembler = Reassembler()
        l2Part?.cancel()
        l2Part = null
        link2 = Link2Decoder()
        link2Expected = true
        lastRx = 0.0
        rxBytes = 0
        plainStatus = 0
        lastNotification = null
        deviceID = g.device.address
        // ATT MTU as the callback reported it (the old BLE112 gives 23, the BGM220S 247); unknown stays unknown
        stats.mtu = pendingMtu
        stats.mtuSource = pendingMtuSource
        stats.ownModule = g.getService(OWN_SERVICE) != null
        stats.moduleVersion = null                       // a version never spans two connections
        // Our module's version is read before the link counts as up: Android runs one GATT operation at a time, and
        // the version is shown only, so a read that is refused or not answered within STATE_READ_WAIT is skipped.
        val st = if (stats.ownModule) g.getService(OWN_SERVICE)?.getCharacteristic(OWN_STATE) else null
        if (st != null && g.readCharacteristic(st)) {
            gattLog.add("reading our module's state")
            stateReading = true
            val token = ++stateReadToken                 // a timer of an earlier read never ends this one
            main.postDelayed({
                if (stateReading && g === gatt && token == stateReadToken) {
                    stateReading = false
                    gattLog.add("no module state within ${STATE_READ_WAIT} ms")
                    linkUp(g)
                }
            }, STATE_READ_WAIT)
            return
        }
        linkUp(g)
    }

    private var stateReading = false
    private var stateReadToken = 0

    private fun stateRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        if (g !== gatt) return
        val w = inFlight
        val own = w?.own
        if (own != null && own.read && own.own == c.uuid) {
            gattLog.add("read of ${c.uuid}: status ${GattLog.statusName(status)}, ${value.size} bytes")
            if (status == BluetoothGatt.GATT_SUCCESS) own.value = value
            finishWrite(if (status == BluetoothGatt.GATT_SUCCESS) null else LinkError.AttRefused(status))
            return
        }
        if (w == null && staleRead) {
            staleRead = false
            if (staleWrites > 0) {
                staleWrites -= 1
                if (staleWrites == 0) staleTimer?.cancel()
                gattLog.add("that was the late answer of a read that had timed out")
            }
            return
        }
        if (c.uuid != OWN_STATE || !stateReading) return
        stateReading = false
        if (status == BluetoothGatt.GATT_SUCCESS) stats.moduleVersion = BluetoothModule.moduleVersion(value)
        gattLog.add("module state read: status ${GattLog.statusName(status)}, version ${stats.moduleVersion ?: "not known"}")
        linkUp(g)
    }

    private fun linkUp(g: BluetoothGatt) {
        if (g !== gatt || state != LinkState.CONNECTING) return
        stats.connections += 1
        connectTries = 0
        connectedAt = SystemClock.elapsedRealtime()
        linkWrites = 0
        gattLog.add("link up: subscription confirmed, MTU ${stats.mtu ?: "unknown"}")
        set(LinkState.CONNECTED, deviceName ?: "121GW")
    }

    private fun notified(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, t: Instant) {
        if (g !== gatt || c.uuid != CHARACTERISTIC || value.isEmpty()) return
        gattLog.notification(value)
        received(value, t)
    }

    private fun characteristicWritten(g: BluetoothGatt, status: Int) {
        val w = inFlight
        val ms = w?.let { Instant.now().timeIntervalSince(it.started) * 1000 }
        if (w?.fast != true || status != BluetoothGatt.GATT_SUCCESS) gattLog.add("onCharacteristicWrite: status ${GattLog.statusName(status)}" +
            (ms?.let { String.format(java.util.Locale.ROOT, ", %.0f ms after the write call", it) } ?: ", no write was waiting"))
        if (g !== gatt) return
        if (w == null) {
            // the late confirmation of a write that timed out while the link was kept: it belongs to that write, not to a later one
            if (staleWrites > 0) {
                staleWrites -= 1
                if (staleWrites == 0) staleTimer?.cancel()
                gattLog.add("that was the late confirmation of a write that had timed out")
            }
            return
        }
        if (w.paced) return                                  // a write paced by time (API 31, 32): its callback, if any, is not awaited
        if (w.own?.read == true) return                      // a write callback while a read waits: not its answer
        finishWrite(
            if (status == BluetoothGatt.GATT_SUCCESS) null
            else if (w.own != null) LinkError.AttRefused(status)
            else LinkError.WriteFailed("Bluetooth status $status"),
        )
    }

    // MARK: receive

    private fun received(chunk: ByteArray, t: Instant) {
        lastRx = nowSeconds()
        l2Part?.cancel()
        l2Part = null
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
        if (decoder.locked && decoder.buffer.isNotEmpty() && !decoder.partStale) {
            l2Part = after(Link2Block.quiet) {
                if (link2 === decoder && link2Expected) decoder.markPartial()
            }
        }
    }

    /**
     * E1h: (blocks lost plus parts marked partial, time of the last notification) for CardClient.damage, so a careful
     * card request is sent again once the meter has been quiet after a damaged answer.  Main thread, as received().
     */
    fun l2Damage(): Pair<Int, Double> {
        val s = link2.stats
        return Pair(if (link2Expected) s.lost + s.partial else 0, lastRx)
    }

    private fun deliver(plain: ByteArray, t: Instant) {
        if (plain.isEmpty()) return
        for (f in reassembler.feed(plain)) {
            if (f.kind == FrameKind.STATUS) plainStatus += 1
            onFrame?.invoke(f, t)
        }
    }

    // MARK: writes

    /**
     * The most bytes one write may carry: the ATT payload, MTU - 3 (opcode and handle), once the stack reported the MTU;
     * 20 (the payload of the default MTU 23) while it is unknown.  A longer write with response would be sent by the
     * stack as a long write (prepare / execute), which a simple module may not support; a write without response is cut
     * by the stack's own limit.  A packet longer than this is therefore cut here into consecutive writes.
     *
     * Cutting is safe: the meter receives the writes as a byte stream.  The Bluetooth module hands the bytes to USART2,
     * whose interrupt puts every received byte into a ring that the packet parser reads byte by byte (firmware
     * src/ble/bft.s: bft_rx_byte, and bootloader src/bl_ble.s: the packet is assembled byte by byte and dropped only after
     * GAP_TICKS = 20 ticks, 200 ms, without a byte).  The iPhone code (MeterLink.swift) writes a whole packet and leaves
     * the cutting to CoreBluetooth, which cuts a long write the same way.  The next piece goes out when the previous
     * one is confirmed (or after the 20 ms gap), far inside the 200 ms.
     */
    private fun payloadLimit(): Int {
        val m = stats.mtu ?: return DEFAULT_PAYLOAD
        return max(DEFAULT_PAYLOAD, min(m - 3, MAX_PAYLOAD))
    }

    private fun pumpWrites() {
        if (inFlight != null || writeQueue.isEmpty()) return
        val g = gatt
        val c = dataChar
        if (g == null || c == null || state != LinkState.CONNECTED) {
            failWrites(LinkError.NotConnected)
            return
        }
        if (staleWrites > 0) {
            // an earlier write timed out and its confirmation may still come: a new write could be mistaken for it
            failQueued(LinkError.WriteFailed("an earlier write is still unconfirmed"))
            return
        }
        val item = writeQueue.first()
        if (item.own != null) {
            startOwn(g, item)
            return
        }
        if (item.data.isEmpty()) {
            writeQueue.removeFirst()
            item.done.complete(Unit)
            pumpWrites()
            return
        }
        // the write type follows the characteristic: WRITE -> with response (as the iPhone's .withResponse), only
        // WRITE_NO_RESPONSE -> without response, paced by the write callback (API 33 and newer send it for these writes too)
        // or by a time gap (API 31, 32)
        val props = c.properties
        val canWrite = props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        val canWriteNoResponse = props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        if (!canWrite && !canWriteNoResponse) {
            writeQueue.removeFirst()
            rejectWrite(item.done, LinkError.WriteFailed("the meter's characteristic has no write property (${GattLog.propertyNames(props)})"))
            pumpWrites()
            return
        }
        // our own module firmware: only the last piece of a packet with response, and that only when it is to be confirmed;
        // every Android version calls back for these writes (its BluetoothGatt takes no other write before)
        val from = item.offset
        val fast = fastWrite && (from + payloadLimit() < item.data.size || !item.confirm)
        val type = if (canWrite && !fast) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val paced = !fast && type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE && Build.VERSION.SDK_INT < 33
        val chunk = item.data.copyOfRange(from, from + min(item.data.size - from, payloadLimit()))
        item.offset = from + chunk.size
        val final = item.offset >= item.data.size
        if (final) writeQueue.removeFirst()
        inFlight = PendingWrite(chunk, Instant.now(), item.done, final, paced, fast)
        lastWrite = Instant.now()
        val part = if (from == 0 && final) "" else " (bytes $from to ${item.offset - 1} of ${item.data.size})"
        val started: Boolean
        var refusal = "the Bluetooth stack refused the write"
        if (Build.VERSION.SDK_INT >= 33) {
            val code = g.writeCharacteristic(c, chunk, type)
            started = code == BluetoothGatt.GATT_SUCCESS
            if (!fast || !started) gattLog.add("writeCharacteristic: ${chunk.size} bytes$part, ${GattLog.writeTypeName(type)}, returned ${GattLog.returnName(code)}")
            if (!started) refusal += " (${GattLog.returnName(code)})"
        } else {
            @Suppress("DEPRECATION") val sent = run {
                c.writeType = type
                c.value = chunk
                g.writeCharacteristic(c)
            }
            started = sent
            if (!fast || !sent) gattLog.add("writeCharacteristic: ${chunk.size} bytes$part, ${GattLog.writeTypeName(type)}, returned $sent")
        }
        if (!started) {
            finishWrite(LinkError.WriteFailed(refusal))
            return
        }
        writeTimer = if (paced) after(NO_RESPONSE_GAP) { finishWrite(null) } else after(WRITE_WAIT) { finishWrite(LinkError.Timeout) }
    }

    /** The read or write of our module's characteristic at the head of the queue. */
    private fun startOwn(g: BluetoothGatt, item: QueuedWrite) {
        writeQueue.removeFirst()
        val uuid = item.own ?: return
        val c = g.getService(OWN_SERVICE)?.getCharacteristic(uuid)
        if (c == null) {
            rejectWrite(item.done, LinkError.WriteFailed("the module has no characteristic $uuid of our module firmware"))
            pumpWrites()
            return
        }
        inFlight = PendingWrite(item.data, Instant.now(), item.done, final = true, paced = false, fast = false, own = item)
        val started: Boolean = if (item.read) {
            g.readCharacteristic(c)
        } else if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, item.data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION") val sent = run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = item.data
                g.writeCharacteristic(c)
            }
            sent
        }
        gattLog.add((if (item.read) "readCharacteristic" else "writeCharacteristic (${item.data.size} bytes)") + " $uuid: " +
            if (started) "started" else "refused by the stack")
        if (!started) {
            finishWrite(LinkError.WriteFailed("the Bluetooth stack refused the request"))
            return
        }
        writeTimer = after(WRITE_WAIT) { finishWrite(LinkError.Timeout) }
    }

    /** True while a write that was not confirmed in time need not cost the connection (see finishWrite). */
    private fun keepLinkAfterTimeout(): Boolean =
        SystemClock.elapsedRealtime() - connectedAt < FIRST_WINDOW_MS || (linkWrites == 0 && gattLog.notifications > 0)

    private fun finishWrite(error: LinkError?) {
        writeTimer?.cancel()
        writeTimer = null
        val w = inFlight ?: return
        inFlight = null
        if (error != null) {
            writeQueue.removeAll { it.done === w.done }      // the rest of a cut packet is dropped with it
            rejectWrite(w.done, error)
            val g = gatt
            if (error === LinkError.Timeout && g != null) {
                if (keepLinkAfterTimeout()) {
                    // within the first FIRST_WINDOW_MS of the link, or with notifications arriving and no write ever confirmed:
                    // the receiving side works, so the link stays; the confirmation may still come (characteristicWritten
                    // recognises it), and until it does no new write is started
                    staleWrites += 1
                    if (w.own?.read == true) staleRead = true
                    gattLog.add("write not confirmed within ${WRITE_WAIT.toInt()} s; the link is kept (${gattLog.notifications} notifications, $linkWrites writes confirmed)")
                    staleTimer?.cancel()
                    staleTimer = after(STALE_WAIT) {
                        if (staleWrites > 0 && g === gatt) {
                            gattLog.add("no late confirmation within ${STALE_WAIT.toInt()} s")
                            failWrites(LinkError.Cancelled)
                            gattDisconnect(g, "a write stayed unconfirmed")
                        }
                    }
                    pumpWrites()
                    return
                }
                // a write not confirmed in time: a late confirmation would complete the next write, so the
                // connection is ended (the disconnect callback searches the meter again while it is wanted)
                gattLog.add("write not confirmed within ${WRITE_WAIT.toInt()} s")
                failWrites(LinkError.Cancelled)
                gattDisconnect(g, "a write was not confirmed in time")
                return
            }
        } else if (w.own != null) {
            w.done.complete(Unit)                            // not a write to the meter: not counted
        } else {
            stats.writes += 1
            linkWrites += 1
            if (!w.paced) {
                stats.writeTimes.add(Instant.now().timeIntervalSince(w.started))
                if (stats.writeTimes.size > LinkStatistics.KEEP) stats.writeTimes.removeAt(0)
            }
            if (w.final) w.done.complete(Unit)
        }
        pumpWrites()
    }

    /** Counts a failed write and hands the error to the caller that waits for it. */
    private fun rejectWrite(done: CompletableDeferred<Unit>, error: LinkError) {
        stats.writeErrors += 1
        stats.lastWriteError = Instant.now() to (error.message ?: "")
        done.completeExceptionally(error)
    }

    private fun failWrites(e: LinkError) {
        writeTimer?.cancel()
        writeTimer = null
        inFlight?.let {
            inFlight = null
            it.done.completeExceptionally(e)
        }
        failQueued(e)
    }

    /** Fails the writes still waiting in the queue (not the one in flight). */
    private fun failQueued(e: LinkError) {
        val q = ArrayList(writeQueue)
        writeQueue.clear()
        for (item in q) item.done.completeExceptionally(e)
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0bd51666-e7cb-469b-8e4d-2742f1ba77cc")
        val CHARACTERISTIC: UUID = UUID.fromString("e7add780-b042-4876-aae1-112855353cc1")
        val OWN_SERVICE: UUID = UUID.fromString(BluetoothModule.ownService)
        val OWN_STATE: UUID = UUID.fromString(BluetoothModule.ownState)
        val OWN_SETTINGS: UUID = UUID.fromString(Module.ownSettings)
        const val STATE_READ_WAIT = 2000L                // ms for our module's state at connect (shown only)
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val SCAN_SECONDS = 6.0
        const val WRITE_WAIT = 5.0
        const val RETRY_SECONDS = 3.0
        const val QUICK_RETRY = 0.5
        const val MIN_SCAN_CYCLE = 7.0          // seconds between scan starts (Android allows 5 starts per 30 s)
        const val L2_IDLE_FLUSH = 0.5
        const val NOT_FOUND = "no 121GW found: meter on, Bluetooth on (long PEAK), other Bluetooth apps closed?"
        private const val MTU_REQUEST = 247
        private const val MTU_DELAY = 0.6           // seconds between STATE_CONNECTED and the MTU request (the first request is dropped by some phones)
        private const val RECONNECT_PAUSE = 1.0     // seconds between close() and the next connection try after status 133 / 8 / 62
        private const val CONNECT_RETRIES = 3       // tries after the first one, so at most 4 connection attempts in a row
        private val RETRY_STATUSES = intArrayOf(133, 8, 62)
        private const val DEFAULT_PAYLOAD = 20      // ATT payload of the default MTU 23, used while the MTU is unknown
        private const val MAX_PAYLOAD = 512         // the longest attribute value (ATT)
        private const val NO_RESPONSE_GAP = 0.02    // seconds between writes without response where no callback paces them (API 31, 32)
        private const val FIRST_WINDOW_MS = 10_000L // a write timeout in the first seconds of the link does not end it
        private const val STALE_WAIT = 20.0         // seconds a timed-out write may stay unconfirmed before the link is ended after all
        private const val MTU_WAIT = 3.0            // seconds to wait for the MTU answer of a module that does not give one
        private const val CCCD_OFF_DELAY_MS = 250L // time for the "notifications off" write to go out before the disconnect
        private const val CLOSE_DELAY_MS = 1500L    // Android needs a moment to send the disconnect before close()
    }
}

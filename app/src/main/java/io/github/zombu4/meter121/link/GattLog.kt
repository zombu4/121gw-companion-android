// The Bluetooth diagnosis of the report (section "[bluetooth diagnosis]", GitHub issue 44 of 121GW-Open-Firmware): what the
// phone and its Bluetooth adapter are, what the meter looked like to the stack, and a log of every GATT call and callback
// of the connection, with a time stamp in milliseconds since the connection attempt began, so that one report shows why a
// phone does not get a connection, a subscription or a notification.
//
// The log lives in memory only (no file) and is written and read on the main thread, where MeterLink handles every GATT
// callback.  It keeps the last LOG_CAPACITY events; it is cleared when the user starts a new search (MeterLink.connect /
// browse), so the connection that just failed is still in the report while the link searches again by itself.

package io.github.zombu4.meter121.link

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.Locale

class GattLog {
    private val ring = ArrayDeque<String>()
    private var t0 = SystemClock.elapsedRealtime()
    private var dropped = 0                                 // events pushed out of the ring since the last clear
    var notifications = 0                                   // notifications of this connection attempt
        private set
    var notifiedBytes = 0
        private set

    /** The service table of the last discovery (kept apart from the ring, so a flood of events cannot push it out). */
    var serviceTable: List<String> = emptyList()

    /** A new connection attempt begins: the time stamps count from now, the notification counts start again. */
    fun begin() {
        t0 = SystemClock.elapsedRealtime()
        notifications = 0
        notifiedBytes = 0
    }

    /** The user started a new search: forget the previous connection's events. */
    fun clear() {
        ring.clear()
        dropped = 0
        serviceTable = emptyList()
        begin()
    }

    fun add(text: String) {
        ring.addLast(String.format(Locale.ROOT, "%7d ms  %s", SystemClock.elapsedRealtime() - t0, text))
        if (ring.size > LOG_CAPACITY) {
            ring.removeFirst()
            dropped += 1
        }
    }

    /** One notification: the first LISTED are logged with their length and first bytes, the rest are only counted. */
    fun notification(value: ByteArray) {
        notifications += 1
        notifiedBytes += value.size
        if (notifications <= LISTED) add("notification $notifications: ${value.size} bytes, first bytes ${hexHead(value)}")
        else if (notifications == LISTED + 1) add("further notifications are only counted (see the summary below)")
    }

    fun lines(): List<String> {
        val out = ArrayList<String>()
        out.add("  GATT events of the last connection attempt (milliseconds since it began; newest ${LOG_CAPACITY} kept" +
            (if (dropped > 0) ", $dropped older ones dropped" else "") + "):")
        if (ring.isEmpty()) out.add("    none (no connection attempt since the app started or since the last search was started)")
        for (e in ring) out.add("    $e")
        out.add("  notifications of this attempt: $notifications, $notifiedBytes bytes")
        if (serviceTable.isNotEmpty()) {
            out.add("  service table of the last discovery:")
            for (s in serviceTable) out.add("    $s")
        }
        return out
    }

    companion object {
        const val LOG_CAPACITY = 300
        const val LISTED = 20

        /** The first 8 bytes as hex, with "..." when there are more. */
        fun hexHead(b: ByteArray): String =
            b.take(8).joinToString(" ") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) } + if (b.size > 8) " ..." else ""

        fun hex(b: ByteArray): String = b.joinToString(" ") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }

        /** The status of a GATT callback with its name where it has one (0 success, 8 timeout, 19, 22, 62, 133), else the number. */
        fun statusName(status: Int): String = when (status) {
            0 -> "0 success"
            8 -> "8 timeout"
            19 -> "19 peer terminated"
            22 -> "22 local host terminated"
            62 -> "62 failed to establish"
            133 -> "133 GATT_ERROR"
            else -> "$status"
        }

        fun stateName(state: Int): String = when (state) {
            BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
            BluetoothProfile.STATE_CONNECTING -> "connecting"
            BluetoothProfile.STATE_CONNECTED -> "connected"
            BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
            else -> "state $state"
        }

        /** The return code of an API 33 call (writeCharacteristic, writeDescriptor) by its BluetoothStatusCodes name. */
        fun returnName(code: Int): String = when (code) {
            BluetoothStatusCodes.SUCCESS -> "0 SUCCESS"
            BluetoothStatusCodes.ERROR_BLUETOOTH_NOT_ENABLED -> "$code ERROR_BLUETOOTH_NOT_ENABLED"
            BluetoothStatusCodes.ERROR_BLUETOOTH_NOT_ALLOWED -> "$code ERROR_BLUETOOTH_NOT_ALLOWED"
            BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED -> "$code ERROR_DEVICE_NOT_BONDED"
            BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION -> "$code ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION"
            BluetoothStatusCodes.ERROR_PROFILE_SERVICE_NOT_BOUND -> "$code ERROR_PROFILE_SERVICE_NOT_BOUND"
            BluetoothStatusCodes.ERROR_GATT_WRITE_NOT_ALLOWED -> "$code ERROR_GATT_WRITE_NOT_ALLOWED"
            BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> "$code ERROR_GATT_WRITE_REQUEST_BUSY"
            BluetoothStatusCodes.ERROR_UNKNOWN -> "ERROR_UNKNOWN"
            else -> "$code"
        }

        fun writeTypeName(type: Int): String = when (type) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT -> "WRITE_TYPE_DEFAULT (with response)"
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE -> "WRITE_TYPE_NO_RESPONSE"
            BluetoothGattCharacteristic.WRITE_TYPE_SIGNED -> "WRITE_TYPE_SIGNED"
            else -> "write type $type"
        }

        fun propertyNames(p: Int): String {
            val n = ArrayList<String>()
            if (p and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) n.add("BROADCAST")
            if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) n.add("READ")
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) n.add("WRITE_NO_RESPONSE")
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) n.add("WRITE")
            if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) n.add("NOTIFY")
            if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) n.add("INDICATE")
            if (p and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) n.add("SIGNED_WRITE")
            if (p and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) n.add("EXTENDED_PROPS")
            return if (n.isEmpty()) "none (0x%02X)".format(p) else n.joinToString("|") + " (0x%02X)".format(p)
        }

        /** The attribute permissions of a characteristic or descriptor (the bits are the same for both). */
        fun permissionNames(p: Int): String {
            val n = ArrayList<String>()
            if (p and BluetoothGattCharacteristic.PERMISSION_READ != 0) n.add("READ")
            if (p and BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED != 0) n.add("READ_ENCRYPTED")
            if (p and BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED_MITM != 0) n.add("READ_ENCRYPTED_MITM")
            if (p and BluetoothGattCharacteristic.PERMISSION_WRITE != 0) n.add("WRITE")
            if (p and BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED != 0) n.add("WRITE_ENCRYPTED")
            if (p and BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED_MITM != 0) n.add("WRITE_ENCRYPTED_MITM")
            if (p and BluetoothGattCharacteristic.PERMISSION_WRITE_SIGNED != 0) n.add("WRITE_SIGNED")
            if (p and BluetoothGattCharacteristic.PERMISSION_WRITE_SIGNED_MITM != 0) n.add("WRITE_SIGNED_MITM")
            return if (n.isEmpty()) "none" else n.joinToString("|")
        }

        /** Every service, characteristic and descriptor the stack discovered, with properties and permissions. */
        fun describeServices(services: List<BluetoothGattService>): List<String> {
            val out = ArrayList<String>()
            for (s in services) {
                out.add("service ${s.uuid}")
                for (c in s.characteristics) {
                    out.add("  characteristic ${c.uuid}: properties ${propertyNames(c.properties)}, permissions ${permissionNames(c.permissions)}")
                    for (d in c.descriptors) out.add("    descriptor ${d.uuid}: permissions ${permissionNames(d.permissions)}")
                }
            }
            if (out.isEmpty()) out.add("no services")
            return out
        }

        private fun bondName(b: Int): String = when (b) {
            BluetoothDevice.BOND_NONE -> "not bonded"
            BluetoothDevice.BOND_BONDING -> "bonding"
            BluetoothDevice.BOND_BONDED -> "bonded"
            else -> "bond state $b"
        }

        private fun deviceTypeName(t: Int): String = when (t) {
            BluetoothDevice.DEVICE_TYPE_LE -> "LE"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "dual (LE and classic)"
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
            BluetoothDevice.DEVICE_TYPE_UNKNOWN -> "unknown"
            else -> "type $t"
        }

        private fun addressTypeName(t: Int): String = when (t) {
            BluetoothDevice.ADDRESS_TYPE_PUBLIC -> "public"
            BluetoothDevice.ADDRESS_TYPE_RANDOM -> "random"
            BluetoothDevice.ADDRESS_TYPE_ANONYMOUS -> "anonymous"
            BluetoothDevice.ADDRESS_TYPE_UNKNOWN -> "unknown"
            else -> "address type $t"
        }

        private fun row(k: String, v: String): String = "  " + k.padEnd(26).take(26) + " " + v

        /** `read()`, or a note when the stack refuses it (a missing permission, Bluetooth switched off meanwhile). */
        private fun <T> safe(read: () -> T, show: (T) -> String): String = try {
            show(read())
        } catch (e: Exception) {
            "not available (${e.javaClass.simpleName})"
        }

        /**
         * The report lines about the phone, its Bluetooth adapter, the permissions and the meter as the stack knows it.
         * The meter's name and address type etc. come from the device object of the discovery; RSSI is the discovery's.
         */
        @android.annotation.SuppressLint("MissingPermission")
        fun phoneLines(context: Context, adapter: BluetoothAdapter?, meter: BluetoothDevice?, meterRssi: Int?): List<String> {
            fun granted(p: String): String =
                if (ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED) "granted" else "not granted"
            val l = ArrayList<String>()
            l.add(row("phone", "${Build.MANUFACTURER} ${Build.MODEL}"))
            l.add(row("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}"))
            l.add(row("Bluetooth", if (adapter == null) "no adapter" else if (safe({ adapter.isEnabled }, { it.toString() }) == "true") "on" else "off"))
            if (adapter != null) {
                l.add(row("LE 2M PHY", safe({ adapter.isLe2MPhySupported }, { if (it) "supported" else "not supported" })))
                l.add(row("LE coded PHY", safe({ adapter.isLeCodedPhySupported }, { if (it) "supported" else "not supported" })))
                l.add(row("extended advertising", safe({ adapter.isLeExtendedAdvertisingSupported }, { if (it) "supported" else "not supported" })))
                l.add(row("max advertising length", safe({ adapter.leMaximumAdvertisingDataLength }, { "$it bytes" })))
            }
            l.add(row("BLUETOOTH_SCAN", granted(Manifest.permission.BLUETOOTH_SCAN)))
            l.add(row("BLUETOOTH_CONNECT", granted(Manifest.permission.BLUETOOTH_CONNECT)))
            l.add(row("fine location", granted(Manifest.permission.ACCESS_FINE_LOCATION)))
            l.add(row("coarse location", granted(Manifest.permission.ACCESS_COARSE_LOCATION)))
            if (meter == null) {
                l.add(row("meter device", "none seen yet"))
            } else {
                l.add(row("meter name", safe({ meter.name }, { it ?: "none reported" })))
                // BluetoothDevice.getAddressType exists from API 35 (SDK 36 api-versions.xml); older phones do not tell
                l.add(row("meter address type", if (Build.VERSION.SDK_INT >= 35) safe({ meter.addressType }, { addressTypeName(it) }) else "not available before Android 15"))
                l.add(row("meter bond state", safe({ meter.bondState }, { bondName(it) })))
                l.add(row("meter device type", safe({ meter.type }, { deviceTypeName(it) })))
                l.add(row("meter signal", meterRssi?.let { "$it dBm at discovery" } ?: "unknown"))
            }
            return l
        }
    }
}

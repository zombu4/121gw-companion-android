// The foreground service (type connectedDevice, and microphone while voice notes listen) that keeps the app's process
// running while the link to the meter is wanted or a recording runs, as the iPhone's Bluetooth background mode does.  The
// service itself does nothing else: the link, the controller and the recording live in the application object
// (MeterApplication); this holds the notification Android requires and tells Android what the process is doing.

package io.github.zombu4.meter121.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.zombu4.meter121.MainActivity
import io.github.zombu4.meter121.R

class MeterService : Service() {
    // Held for as long as this service runs, i.e. while an update runs, a recording runs or the link is wanted (the
    // controller stops the service when none of these holds), so the CPU keeps serving the link with the screen off.
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun holdWakeLock() {
        if (wakeLock?.isHeld == true) return
        val wl = wakeLock ?: getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "121gw:link")
            .also { it.setReferenceCounted(false); wakeLock = it }
        wl.acquire()
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: RuntimeException) {
            // already released
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running = false
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
        val mic = intent?.getBooleanExtra(EXTRA_MIC, false) == true &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (mic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        ensureChannel(this)
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this, text), type)
            running = true
            refusedAt = 0L
            micType = mic
            holdWakeLock()
        } catch (e: Exception) {
            // Android refused the foreground start (e.g. the Bluetooth permission was withdrawn): nothing to keep alive;
            // sync() does not ask again for RETRY_AFTER_MS, or until the next user action
            running = false
            refusedAt = SystemClock.elapsedRealtime()
            releaseWakeLock()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "meter_connection"
        const val NOTIFICATION_ID = 1
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_MIC = "mic"
        private const val ACTION_STOP = "io.github.zombu4.meter121.STOP"

        @Volatile var running = false
            private set

        /** When Android last refused a foreground start (elapsedRealtime), 0 = not refused; see sync(). */
        @Volatile private var refusedAt = 0L
        private const val RETRY_AFTER_MS = 30_000L

        /** A user action (connect, record, update): the next sync() may ask Android for the foreground start again. */
        fun userAction() {
            refusedAt = 0L
        }

        /** True while the running service carries the microphone type. */
        @Volatile private var micType = false

        private fun ensureChannel(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(CHANNEL, c.getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
                ch.description = c.getString(R.string.notification_channel_description)
                nm.createNotificationChannel(ch)
            }
        }

        private fun notification(c: Context, text: String): Notification {
            val open = PendingIntent.getActivity(
                c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(c.getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        /**
         * Starts the service (from the foreground: a user action) or, when it runs, refreshes its notification text and
         * the microphone flag; `wanted` false stops it.  Never throws: Android may refuse a start from the background.
         */
        fun sync(c: Context, wanted: Boolean, text: String, mic: Boolean) {
            try {
                if (!wanted) {
                    if (running) c.startService(Intent(c, MeterService::class.java).setAction(ACTION_STOP))
                    return
                }
                // the connectedDevice type needs the Bluetooth permission; without it Android would refuse the start
                if (ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
                if (!running && refusedAt != 0L && SystemClock.elapsedRealtime() - refusedAt < RETRY_AFTER_MS) return   // refused lately: back off
                val i = Intent(c, MeterService::class.java).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_MIC, mic)
                if (running && mic == micType) {
                    // a running service with the same type: only the notification text changes
                    ensureChannel(c)
                    c.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(c, text))
                } else {
                    ContextCompat.startForegroundService(c, i)
                }
            } catch (_: Exception) {
                // a start from the background was refused; the process keeps running while Android allows it
                refusedAt = SystemClock.elapsedRealtime()
            }
        }
    }
}

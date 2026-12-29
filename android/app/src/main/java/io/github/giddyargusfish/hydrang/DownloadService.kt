package io.github.giddyargusfish.hydrang

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps the process alive while downloads run. The
 * downloads themselves live in [DownloadManager]; this service holds the
 * notification, the CPU and Wi-Fi locks, and reacts to the system stopping it.
 *
 * Service type: `specialUse` on Android 14+ (API 34), `dataSync` below. Android
 * 15 caps `dataSync` services at six hours a day, which a large overnight queue
 * hits; `specialUse` has no such cap. HydraNG is not distributed through Google
 * Play, whose review is what `specialUse` would otherwise have to pass; the
 * subtype is declared in the manifest. [onTimeout] still pauses cleanly should
 * the system time the service out anyway.
 *
 * Locks: a partial wake lock (so transfers keep going with the screen off) and
 * a Wi-Fi lock (so the radio does not drop to power-save and throttle them),
 * held only while at least one download is actually transferring. Both carry a
 * timeout and are renewed while work continues, so a missed release can never
 * hold them for long.
 *
 * START_STICKY: if Android kills the process, it restarts the service, which
 * recreates the engine, restores the range maps and resumes wanted jobs.
 */
class DownloadService : Service() {

    companion object {
        private const val TAG = "HydraNG"

        /** Each lock acquisition expires on its own after this long. */
        private const val LOCK_TIMEOUT_MS = 10 * 60_000L

        /** Re-acquire this often while downloads are active, before the timeout lapses. */
        private const val LOCK_RENEW_MS = 8 * 60_000L

        @Volatile var running = false
            private set

        @Volatile private var instance: DownloadService? = null

        fun ensureRunning(context: Context) {
            if (running) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
            } catch (t: Throwable) {
                // Android 12+ refuses to start a foreground service from the
                // background. The work stays wanted and resumes when HydraNG
                // is next opened.
                Log.w(TAG, "could not start download service", t)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }

        /** Called on every progress refresh: hold the locks only while something transfers. */
        fun onActivityChanged(active: Boolean) {
            instance?.setActive(active)
        }

        /** The foreground-service type to start with on this Android version. */
        fun serviceType(sdk: Int = Build.VERSION.SDK_INT): Int = when {
            sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            sdk >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var active = false
    private val renew = object : Runnable {
        override fun run() {
            if (active) {
                acquireLocks()
                handler.postDelayed(this, LOCK_RENEW_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = DownloadManager.get(this)
        try {
            ServiceCompat.startForeground(
                this,
                Notifications.PROGRESS_ID,
                Notifications.progressNotification(this, manager.items.value),
                serviceType(),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground refused", t)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!manager.hasPendingWork()) stopSelf()
        return START_STICKY
    }

    private fun setActive(now: Boolean) {
        handler.post {
            if (now == active) return@post
            active = now
            handler.removeCallbacks(renew)
            if (now) {
                acquireLocks()
                handler.postDelayed(renew, LOCK_RENEW_MS)
            } else {
                releaseLocks()
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HydraNG:downloads")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            // Not reference-counted: acquiring again just pushes the timeout out.
            wl.acquire(LOCK_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "wake lock unavailable", t)
        }
        try {
            val lock = wifiLock ?: newWifiLock()?.also { wifiLock = it }
            if (lock != null && !lock.isHeld) lock.acquire()
        } catch (t: Throwable) {
            Log.w(TAG, "Wi-Fi lock unavailable", t)
        }
    }

    @Suppress("DEPRECATION")
    private fun newWifiLock(): WifiManager.WifiLock? {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return null
        // LOW_LATENCY (API 29+) keeps the radio out of power save while the app
        // is in the foreground; HIGH_PERF, deprecated in API 34, is what older
        // releases honour and still applies with the screen off on them.
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        return wm.createWifiLock(mode, "HydraNG:downloads").apply { setReferenceCounted(false) }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
    }

    /** Android 15+ caps dataSync services; pause cleanly and resume next time. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DownloadManager.get(this).suspendForTimeout()
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        instance = null
        handler.removeCallbacks(renew)
        active = false
        releaseLocks()
        val manager = DownloadManager.get(this)
        Thread { manager.snapshotNow() }.start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

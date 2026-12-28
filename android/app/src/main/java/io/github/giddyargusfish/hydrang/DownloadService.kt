package io.github.giddyargusfish.hydrang

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service (type dataSync) that keeps the process alive while
 * downloads run. The downloads themselves live in [DownloadManager]; this
 * service only holds the notification and reacts to the system stopping it.
 *
 * START_STICKY: if Android kills the process, it restarts the service, which
 * recreates the engine, restores the range maps and resumes wanted jobs.
 */
class DownloadService : Service() {

    companion object {
        @Volatile var running = false
            private set

        fun ensureRunning(context: Context) {
            if (running) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
            } catch (t: Throwable) {
                // Android 12+ refuses to start a foreground service from the
                // background. The work stays wanted and resumes when HydraNG
                // is next opened.
                Log.w("HydraNG", "could not start download service", t)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = DownloadManager.get(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            ServiceCompat.startForeground(
                this,
                Notifications.PROGRESS_ID,
                Notifications.progressNotification(this, manager.items.value),
                type,
            )
        } catch (t: Throwable) {
            Log.w("HydraNG", "startForeground refused", t)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!manager.hasPendingWork()) stopSelf()
        return START_STICKY
    }

    /** Android 15+ caps dataSync services; pause cleanly and resume next time. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DownloadManager.get(this).suspendForTimeout()
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        val manager = DownloadManager.get(this)
        Thread { manager.snapshotNow() }.start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

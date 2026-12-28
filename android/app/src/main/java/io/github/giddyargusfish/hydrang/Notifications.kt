package io.github.giddyargusfish.hydrang

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Notification channels, the ongoing progress notification and "download finished" alerts. */
object Notifications {
    const val PROGRESS_ID = 1
    private const val CHANNEL_PROGRESS = "progress"
    private const val CHANNEL_DONE = "done"

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Download progress", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun openAppIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun progressNotification(context: Context, items: List<DownloadItem>): Notification {
        val active = items.filter { it.wanted && !it.state.isTerminal || it.saving }
        val running = active.filter { it.state.isActive }
        val total = active.sumOf { it.total }
        val done = active.sumOf { it.downloaded }
        val speed = running.sumOf { it.bytesPerSecond }
        val title = when {
            running.isNotEmpty() -> if (running.size == 1) running[0].fileName else "Downloading ${running.size} files"
            active.any { it.saving } -> "Saving to Downloads"
            active.any { it.waitingForNetwork } -> "Waiting for network"
            active.isNotEmpty() -> "Waiting to resume"
            else -> "HydraNG"
        }
        val text = buildString {
            if (total > 0) append("${formatBytes(done)} of ${formatBytes(total)}")
            if (speed > 0) append(" · ${formatBytes(speed)}/s")
        }
        val pauseAll = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, ActionReceiver::class.java).setAction(ActionReceiver.ACTION_PAUSE_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (total > 0) {
            builder.setProgress(1000, ((done.toDouble() / total) * 1000).toInt().coerceIn(0, 1000), false)
        } else if (running.isNotEmpty()) {
            builder.setProgress(0, 0, true)
        }
        if (running.isNotEmpty()) builder.addAction(0, "Pause all", pauseAll)
        return builder.build()
    }

    /** Refreshes the ongoing notification and stops the service when nothing is left to do. */
    fun updateProgress(context: Context, items: List<DownloadItem>) {
        if (!DownloadService.running) return
        val pending = items.any { (it.wanted && it.state != JobState.COMPLETED) || it.saving }
        if (!pending) {
            DownloadService.stop(context)
            return
        }
        post(context, PROGRESS_ID, progressNotification(context, items))
    }

    fun showCompleted(context: Context, jobId: Long, name: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(name)
            .setContentText("Download complete")
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        post(context, (jobId % 100_000).toInt() + 1_000, n)
    }

    private fun post(context: Context, id: Int, notification: Notification) {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        try {
            nm.notify(id, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted.
        }
    }
}

/** Handles notification actions. */
class ActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PAUSE_ALL = "io.github.giddyargusfish.hydrang.PAUSE_ALL"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_PAUSE_ALL) {
            DownloadManager.get(context).pauseAll()
        }
    }
}

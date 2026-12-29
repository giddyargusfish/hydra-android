package io.github.giddyargusfish.hydrang

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Notification channels, the ongoing progress notification and "download finished" alerts. */
object Notifications {
    const val PROGRESS_ID = 1
    private const val CHANNEL_PROGRESS = "progress"
    private const val CHANNEL_DONE = "done"
    private const val CHANNEL_EVENTS = "events"
    private const val QUEUE_ID_BASE = 200
    private const val BOOT_ID = 300

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, context.tr("Download progress"), NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, context.tr("Finished downloads"), NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_EVENTS, context.tr("Queues, scheduler and failures"), NotificationManager.IMPORTANCE_DEFAULT),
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
            running.isNotEmpty() -> if (running.size == 1) running[0].fileName else context.tr("Downloading files") + ": ${running.size}"
            active.any { it.saving } -> context.tr("Saving to Downloads")
            active.any { it.pauseReason.isNotBlank() } -> active.first { it.pauseReason.isNotBlank() }.pauseReason
            active.any { it.waitingForNetwork } -> context.tr("Waiting for network")
            active.isNotEmpty() -> context.tr("Waiting to resume")
            else -> "HydraNG"
        }
        val text = buildString {
            if (total > 0) append("${formatBytes(done)} / ${formatBytes(total)}")
            if (speed > 0) append(" · ${formatBytes(speed)}/s")
        }
        val pauseAll = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, ActionReceiver::class.java).setAction(ActionReceiver.ACTION_PAUSE_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_hydra)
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
        if (running.isNotEmpty()) builder.addAction(0, context.tr("Pause All"), pauseAll)
        DownloadService.onActivityChanged(running.isNotEmpty())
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

    fun showCompleted(context: Context, jobId: Long, name: String, uri: String?) {
        val b = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(name)
            .setContentText(context.tr("Download complete"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
        if (!uri.isNullOrBlank()) {
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                context, (jobId % 100_000).toInt() + 5_000,
                Intent.createChooser(view, context.tr("Open with")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(0, context.tr("Open"), pi)
        }
        post(context, (jobId % 100_000).toInt() + 1_000, b.build())
    }

    fun showFailed(context: Context, jobId: Long, name: String, linkExpired: Boolean = false) {
        val b = NotificationCompat.Builder(context, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(name)
            .setContentText(context.tr(if (linkExpired) "The download link expired" else "Download failed"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
        // Any failed file download can take a fresh link; an expired one says so first.
        val refresh = PendingIntent.getActivity(
            context,
            (jobId % 100_000).toInt() + 20_000,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_REFRESH_JOB, jobId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (linkExpired) b.setStyle(NotificationCompat.BigTextStyle().bigText(context.tr("Paste a fresh link to the same file to continue from where it stopped.")))
        b.addAction(0, context.tr("Refresh address"), refresh)
        post(context, failedId(jobId), b.build())
    }

    private fun failedId(jobId: Long) = (jobId % 100_000).toInt() + 1_000

    /** Removes a job's failure notification (its address was refreshed). */
    fun cancelFailed(context: Context, jobId: Long) {
        NotificationManagerCompat.from(context).cancel(failedId(jobId))
    }

    fun showQueueDone(context: Context, queue: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(queue)
            .setContentText(context.tr("Every download in the queue is done"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        post(context, QUEUE_ID_BASE + (queue.hashCode() and 0x3f), n)
    }

    /** The scheduler started a queue but Android would not let the service start from the background. */
    fun showScheduledStart(context: Context, queue: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(context.tr("Scheduled queue started") + ": " + queue)
            .setContentText(context.tr("Tap to keep it downloading in the background"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        post(context, QUEUE_ID_BASE + 64 + (queue.hashCode() and 0x3f), n)
    }

    fun showResumeAfterBoot(context: Context, count: Int) {
        val n = NotificationCompat.Builder(context, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(context.tr("Unfinished downloads") + ": $count")
            .setContentText(context.tr("Tap to resume them"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        post(context, BOOT_ID, n)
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
        when (intent.action) {
            ACTION_PAUSE_ALL -> DownloadManager.get(context).pauseAll()
            ExtensionReceiver.ACTION_APPROVE -> ExtensionReceiver.answer(context, intent.getIntExtra(ExtensionReceiver.EXTRA_REQUEST, -1), true)
            ExtensionReceiver.ACTION_DECLINE -> ExtensionReceiver.answer(context, intent.getIntExtra(ExtensionReceiver.EXTRA_REQUEST, -1), false)
        }
    }
}

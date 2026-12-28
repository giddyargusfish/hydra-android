package io.github.giddyargusfish.hydrang

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * Queue scheduler: start and stop times per queue, on chosen days or once.
 *
 * Uses AlarmManager. With "Alarms & reminders" access (SCHEDULE_EXACT_ALARM,
 * which the user grants on Android 13+), alarms are exact and allowed while
 * idle, and an exact alarm may start the foreground download service from
 * the background. Without it HydraNG falls back to setAndAllowWhileIdle,
 * which Android may deliver up to about an hour late, and if the service
 * can't be started from the background the start is posted as a
 * notification the user taps.
 */
object Scheduler {
    const val ACTION_START = "io.github.giddyargusfish.hydrang.QUEUE_START"
    const val ACTION_STOP = "io.github.giddyargusfish.hydrang.QUEUE_STOP"
    const val EXTRA_QUEUE = "queue"

    fun canExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    private fun pending(context: Context, action: String, queue: String, create: Boolean): PendingIntent? {
        val intent = Intent(context, ScheduleReceiver::class.java).setAction(action).putExtra(EXTRA_QUEUE, queue)
            .setData(android.net.Uri.parse("hydrang://queue/${android.net.Uri.encode(queue)}/$action"))
        val flags = PendingIntent.FLAG_IMMUTABLE or (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    /** Next time (epoch ms) [hhmm] falls on an allowed day, or null. */
    fun nextFire(hhmm: String, days: List<Boolean>, once: Boolean, now: Long = System.currentTimeMillis()): Long? {
        val minutes = Schedule.minutes(hhmm) ?: return null
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, minutes / 60)
            set(Calendar.MINUTE, minutes % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_MONTH, 1)
        if (once) return cal.timeInMillis
        repeat(8) {
            // Calendar: SUNDAY=1 .. SATURDAY=7; days[] is Monday first.
            val idx = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
            if (days.getOrElse(idx) { true }) return cal.timeInMillis
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return null
    }

    fun rescheduleAll(context: Context) {
        val manager = DownloadManager.peek() ?: return
        manager.queues.value.forEach { schedule(context, it) }
    }

    fun schedule(context: Context, q: QueueDef) {
        val am = context.getSystemService(AlarmManager::class.java)
        for ((action, enabled, at) in listOf(
            Triple(ACTION_START, q.schedule.startEnabled, q.schedule.startAt),
            Triple(ACTION_STOP, q.schedule.stopEnabled, q.schedule.stopAt),
        )) {
            pending(context, action, q.name, create = false)?.let { am.cancel(it) }
            if (!enabled) continue
            val time = nextFire(at, q.schedule.days, q.schedule.once && action == ACTION_START) ?: continue
            val pi = pending(context, action, q.name, create = true) ?: continue
            try {
                if (canExact(context)) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi)
                }
            } catch (se: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi)
            }
            AppLog.i("queue \"${q.name}\": ${if (action == ACTION_START) "start" else "stop"} scheduled for ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time))}")
        }
    }
}

/** Fires a queue's scheduled start or stop, then books the next one. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val name = intent.getStringExtra(Scheduler.EXTRA_QUEUE) ?: return
        val manager = DownloadManager.get(context)
        val q = manager.queues.value.firstOrNull { it.name == name } ?: return
        when (intent.action) {
            Scheduler.ACTION_START -> {
                manager.startQueue(name)
                if (!DownloadService.running) Notifications.showScheduledStart(context, name)
                if (q.schedule.once) manager.saveQueue(q.copy(schedule = q.schedule.copy(startEnabled = false)))
            }
            Scheduler.ACTION_STOP -> manager.stopQueue(name)
        }
        Scheduler.rescheduleAll(context)
    }
}

/**
 * After a reboot or an app update: book the queue alarms again. Android 15
 * forbids starting a dataSync foreground service from BOOT_COMPLETED, so
 * unfinished downloads are offered as a notification instead of resumed.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                val manager = runCatching { DownloadManager.get(context) }.getOrNull() ?: return
                Scheduler.rescheduleAll(context)
                if (intent.action == Intent.ACTION_BOOT_COMPLETED && manager.settings.value.resumeAfterReboot) {
                    val n = manager.pendingCount()
                    if (n > 0) Notifications.showResumeAfterBoot(context, n)
                }
            }
        }
    }
}

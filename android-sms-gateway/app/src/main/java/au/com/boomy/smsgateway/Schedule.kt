package au.com.boomy.smsgateway

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

enum class Frequency(val label: String) {
    ONCE("Once"),
    HOURLY("Every hour"),
    DAILY("Every day"),
    WEEKLY("Every week");

    /**
     * First occurrence strictly after [now], stepping forward from [anchor] so the time of day is
     * kept (calendar arithmetic, so daylight saving changes do not shift a daily message).
     * Null for [ONCE].
     */
    fun nextAfter(anchor: Long, now: Long): Long? {
        if (this == ONCE) return null
        val cal = Calendar.getInstance().apply { timeInMillis = anchor }
        val field = when (this) {
            HOURLY -> Calendar.HOUR_OF_DAY
            DAILY -> Calendar.DAY_OF_YEAR
            else -> Calendar.WEEK_OF_YEAR
        }
        var guard = 0
        while (cal.timeInMillis <= now && guard++ < 200_000) cal.add(field, 1)
        return cal.timeInMillis
    }

    companion object {
        fun fromName(name: String?): Frequency = entries.firstOrNull { it.name == name } ?: ONCE
    }
}

data class Schedule(
    val id: String,
    val number: String,
    val nickname: String,
    val template: String,
    val sim: SimChoice,
    val frequency: Frequency,
    val nextRun: Long,
    val enabled: Boolean,
    val lastRun: Long = 0L,
    val lastStatus: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("number", number)
        .put("nickname", nickname)
        .put("template", template)
        .put("sim", sim.name)
        .put("frequency", frequency.name)
        .put("nextRun", nextRun)
        .put("enabled", enabled)
        .put("lastRun", lastRun)
        .put("lastStatus", lastStatus)

    companion object {
        fun fromJson(o: JSONObject) = Schedule(
            id = o.getString("id"),
            number = o.getString("number"),
            nickname = o.optString("nickname"),
            template = o.optString("template"),
            sim = SimChoice.fromName(o.optString("sim")),
            frequency = Frequency.fromName(o.optString("frequency")),
            nextRun = o.optLong("nextRun"),
            enabled = o.optBoolean("enabled", true),
            lastRun = o.optLong("lastRun"),
            lastStatus = o.optString("lastStatus")
        )
    }
}

/** Schedules live in the same private SharedPreferences file as contacts and logs. */
object ScheduleStore {
    private const val KEY = "schedules"
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun all(context: Context): List<Schedule> = synchronized(lock) { read(context) }

    fun get(context: Context, id: String): Schedule? = all(context).firstOrNull { it.id == id }

    fun upsert(context: Context, schedule: Schedule) = synchronized(lock) {
        val list = read(context).toMutableList()
        val index = list.indexOfFirst { it.id == schedule.id }
        if (index >= 0) list[index] = schedule else list.add(schedule)
        write(context, list)
    }

    /** Applies [change] to the stored schedule atomically; returns the new value or null if it no longer exists. */
    fun update(context: Context, id: String, change: (Schedule) -> Schedule): Schedule? = synchronized(lock) {
        val list = read(context).toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = change(list[index])
        list[index] = updated
        write(context, list)
        updated
    }

    fun remove(context: Context, id: String) = synchronized(lock) {
        write(context, read(context).filterNot { it.id == id })
    }

    private fun read(context: Context): List<Schedule> = try {
        val array = JSONArray(prefs(context).getString(KEY, "[]"))
        (0 until array.length()).mapNotNull { i ->
            try {
                array.optJSONObject(i)?.let { Schedule.fromJson(it) }
            } catch (_: Exception) {
                null
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun write(context: Context, list: List<Schedule>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString(KEY, array.toString()).apply()
    }
}

object ScheduleNotifier {
    private const val CHANNEL_ID = "scheduled_sms"

    fun show(context: Context, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Scheduled messages", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Silently dropped by Android if the user has not granted POST_NOTIFICATIONS (API 33+).
        manager.notify((System.nanoTime() and 0x7fffffff).toInt(), notification)
    }
}

object Scheduler {
    const val ACTION_FIRE = "au.com.boomy.smsgateway.SCHEDULE_FIRE"
    const val EXTRA_ID = "au.com.boomy.smsgateway.SCHEDULE_ID"

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, ScheduleAlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    fun cancel(context: Context, id: String) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context, id))
    }

    /** Sets (or clears, when paused) the single alarm for this schedule. */
    fun arm(context: Context, schedule: Schedule) {
        if (!schedule.enabled) {
            cancel(context, schedule.id)
            return
        }
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context, schedule.id)
        try {
            if (canScheduleExact(context)) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.nextRun, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.nextRun, pi)
            }
        } catch (_: SecurityException) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.nextRun, pi)
        }
    }

    /**
     * Alarms are cleared by a reboot or app update. Runs that were missed while the phone was off are
     * skipped, not sent late, so an hourly message does not arrive as a burst on boot.
     */
    fun rearmAll(context: Context) {
        val now = System.currentTimeMillis()
        for (schedule in ScheduleStore.all(context)) {
            if (!schedule.enabled) continue
            var current = schedule
            if (current.nextRun <= now) {
                val next = current.frequency.nextAfter(current.nextRun, now)
                if (next == null) {
                    GatewayLog.append(context, "Scheduled one-off to ${ContactBook.masked(current.number)} was missed while the phone was off; marked finished")
                    current = current.copy(enabled = false)
                } else {
                    GatewayLog.append(context, "Skipped missed scheduled run for ${ContactBook.masked(current.number)}; next run rescheduled")
                    current = current.copy(nextRun = next)
                }
                ScheduleStore.upsert(context, current)
            }
            arm(context, current)
        }
    }

    /**
     * Sends one scheduled message. [manual] is the "Send now" button: it sends immediately and leaves
     * the schedule's timetable untouched. For an alarm, the next alarm is armed before sending so one
     * failure cannot break the chain.
     */
    fun run(context: Context, id: String, manual: Boolean) {
        val app = context.applicationContext
        var schedule = ScheduleStore.get(app, id) ?: return
        if (!manual) {
            if (!schedule.enabled) return
            val next = schedule.frequency.nextAfter(schedule.nextRun, System.currentTimeMillis())
            schedule = ScheduleStore.update(app, id) {
                if (next == null) it.copy(enabled = false) else it.copy(nextRun = next)
            } ?: return
            arm(app, schedule)
        }

        val masked = ContactBook.masked(schedule.number)
        val name = ContactBook.realName(app, schedule.number) ?: schedule.nickname.ifBlank { null }
        val who = name ?: masked
        val kind = if (manual) "Scheduled message (send now)" else "Scheduled message"

        val status: String
        if (MessageTemplate.usesName(schedule.template) && name == null) {
            status = "Failed: template uses {name} but the contact has no nickname"
            GatewayLog.append(app, "$kind to $masked failed: $status")
        } else {
            val body = MessageTemplate.render(schedule.template, name.orEmpty())
            val result = SmsSender.send(app, schedule.number, body, schedule.sim, SendMode.AUTO, "scheduled")
            if (result.ok) {
                status = "Submitted on ${result.simLabel}"
                GatewayLog.append(app, "$kind to $masked submitted on ${result.simLabel} (${result.segments} segment(s)); waiting for Android callback")
            } else {
                status = "Failed: ${result.error}"
                GatewayLog.append(app, "$kind to $masked failed: ${result.error}")
            }
        }

        ScheduleStore.update(app, id) { it.copy(lastRun = System.currentTimeMillis(), lastStatus = status) }
        val ok = status.startsWith("Submitted")
        ScheduleNotifier.show(
            app,
            if (ok) "Scheduled SMS sent" else "Scheduled SMS failed",
            if (ok) "To $who ($masked) · ${status.removePrefix("Submitted on ")}" else "To $who ($masked) · ${status.removePrefix("Failed: ")}"
        )
    }
}

/** Receives the exact/inexact alarm and sends the message. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Scheduler.ACTION_FIRE) return
        val id = intent.getStringExtra(Scheduler.EXTRA_ID) ?: return
        Scheduler.run(context, id, manual = false)
    }
}

/** Re-creates alarms after a reboot or an app update, when Android discards them. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Scheduler.rearmAll(context)
        }
    }
}

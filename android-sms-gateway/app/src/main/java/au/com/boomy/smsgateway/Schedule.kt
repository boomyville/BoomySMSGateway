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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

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
    val lastStatus: String = "",
    /** When a send that fell outside the allowed sending times will be retried; 0 when nothing is held. */
    val retryAt: Long = 0L,
    /** The reschedule test (Dev screen): sends ignore the allowed sending times and every run is recorded. */
    val isTest: Boolean = false,
    /** When above 0 the timetable repeats every this many minutes instead of using [frequency]. */
    val intervalMinutes: Long = 0L,
    /** Stop after this many timetable slots; 0 means no limit. */
    val runLimit: Int = 0,
    /** Timetable slots used so far (sent, held or skipped). */
    val runCount: Int = 0
) {
    /** The next timetable slot strictly after [now], or null when the schedule does not repeat. */
    fun nextRunAfter(anchor: Long, now: Long): Long? =
        if (intervalMinutes > 0L) ScheduleTestLogic.nextAfter(anchor, now, intervalMinutes * 60_000L)
        else frequency.nextAfter(anchor, now)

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
        .put("retryAt", retryAt)
        .put("isTest", isTest)
        .put("intervalMinutes", intervalMinutes)
        .put("runLimit", runLimit)
        .put("runCount", runCount)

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
            lastStatus = o.optString("lastStatus"),
            retryAt = o.optLong("retryAt"),
            isTest = o.optBoolean("isTest", false),
            intervalMinutes = o.optLong("intervalMinutes"),
            runLimit = o.optInt("runLimit", 0),
            runCount = o.optInt("runCount", 0)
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

/** What happened to each run of the reschedule test, kept per test schedule. */
object ScheduleTestLog {
    private val lock = Any()

    private fun key(id: String) = "testruns_$id"
    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun all(context: Context, id: String): List<TestRunRecord> = synchronized(lock) { read(context, id) }

    fun add(context: Context, id: String, record: TestRunRecord) = synchronized(lock) {
        val list = (read(context, id) + record).takeLast(ScheduleTestLogic.MAX_RUNS)
        val array = JSONArray()
        for (r in list) {
            array.put(
                JSONObject()
                    .put("n", r.number).put("due", r.dueAt).put("fired", r.firedAt).put("status", r.status)
                    .put("skipped", r.skippedSlots).put("idle", r.deviceIdle).put("bucket", r.standbyBucket)
            )
        }
        prefs(context).edit().putString(key(id), array.toString()).apply()
    }

    fun clear(context: Context, id: String) = synchronized(lock) {
        prefs(context).edit().remove(key(id)).apply()
    }

    private fun read(context: Context, id: String): List<TestRunRecord> = try {
        val array = JSONArray(prefs(context).getString(key(id), "[]").orEmpty().ifBlank { "[]" })
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let {
                TestRunRecord(
                    number = it.optInt("n"), dueAt = it.optLong("due"), firedAt = it.optLong("fired"),
                    status = it.optString("status"), skippedSlots = it.optInt("skipped"),
                    deviceIdle = it.optBoolean("idle"), standbyBucket = it.optString("bucket")
                )
            }
        }
    } catch (_: Exception) {
        emptyList()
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
    const val ACTION_RETRY = "au.com.boomy.smsgateway.SCHEDULE_RETRY"
    const val EXTRA_ID = "au.com.boomy.smsgateway.SCHEDULE_ID"

    /**
     * Each schedule has up to two alarms: the regular timetable ([retry] = false) and, when a send was
     * held because it fell outside the allowed sending times, a one-off retry alarm. They are separate so
     * a retry never shifts the regular timetable.
     */
    private fun pendingIntent(context: Context, id: String, retry: Boolean): PendingIntent {
        val intent = Intent(context, ScheduleAlarmReceiver::class.java)
            .setAction(if (retry) ACTION_RETRY else ACTION_FIRE)
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context,
            if (retry) "$id#retry".hashCode() else id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Re-sets alarms for runs still in the future, e.g. after the user grants exact alarms (existing
     * alarms were set as inexact). Overdue runs are left alone: their alarm is already pending and
     * re-arming would skip them.
     */
    fun rearmUpcoming(context: Context) {
        val now = System.currentTimeMillis()
        for (schedule in ScheduleStore.all(context)) {
            if (schedule.enabled && schedule.nextRun > now) armChain(context, schedule)
            if (schedule.retryAt > now) armRetry(context, schedule)
        }
    }

    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    fun cancel(context: Context, id: String) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        alarms.cancel(pendingIntent(context, id, retry = false))
        alarms.cancel(pendingIntent(context, id, retry = true))
    }

    internal fun setAlarm(context: Context, triggerAt: Long, pi: PendingIntent) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            if (canScheduleExact(context)) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    /** Sets (or clears, when paused or finished) the regular timetable alarm. */
    fun armChain(context: Context, schedule: Schedule) {
        val pi = pendingIntent(context, schedule.id, retry = false)
        if (schedule.enabled) setAlarm(context, schedule.nextRun, pi)
        else context.getSystemService(AlarmManager::class.java)?.cancel(pi)
    }

    /** Sets (or clears, when nothing is held) the one-off retry alarm. */
    fun armRetry(context: Context, schedule: Schedule) {
        val pi = pendingIntent(context, schedule.id, retry = true)
        if (schedule.retryAt > 0L) setAlarm(context, schedule.retryAt, pi)
        else context.getSystemService(AlarmManager::class.java)?.cancel(pi)
    }

    fun arm(context: Context, schedule: Schedule) {
        armChain(context, schedule)
        armRetry(context, schedule)
    }

    /**
     * Alarms are cleared by a reboot or app update. Regular runs missed while the phone was off are
     * skipped, not sent late, so an hourly message does not arrive as a burst on boot. A held send whose
     * retry time passed while the phone was off is retried at the next allowed time.
     */
    fun rearmAll(context: Context) {
        val now = System.currentTimeMillis()
        for (schedule in ScheduleStore.all(context)) {
            var current = schedule
            if (current.enabled && current.nextRun <= now && current.isTest) {
                // The reschedule test wants to know about slots lost while the phone was off.
                ScheduleTestLog.add(context, current.id, TestRunRecord(current.runCount + 1, current.nextRun, 0L, "phone was off or the app was stopped"))
                val next = current.nextRunAfter(current.nextRun, now)
                val finished = current.runLimit > 0 && current.runCount + 1 >= current.runLimit
                current = current.copy(runCount = current.runCount + 1)
                current = if (next == null || finished) current.copy(enabled = false) else current.copy(nextRun = next)
                ScheduleStore.upsert(context, current)
            } else if (current.enabled && current.nextRun <= now) {
                val next = current.nextRunAfter(current.nextRun, now)
                if (next == null) {
                    GatewayLog.append(context, "Scheduled one-off to ${ContactBook.masked(current.number)} was missed while the phone was off; marked finished")
                    current = current.copy(enabled = false)
                } else {
                    GatewayLog.append(context, "Skipped missed scheduled run for ${ContactBook.masked(current.number)}; next run rescheduled")
                    current = current.copy(nextRun = next)
                }
                ScheduleStore.upsert(context, current)
            }
            if (current.retryAt in 1L..now) {
                val next = SendWindow.nextAllowed(SendWindowStore.load(context), now)
                current = current.copy(retryAt = next ?: 0L)
                ScheduleStore.upsert(context, current)
            }
            arm(context, current)
        }
    }

    /**
     * Handles the regular alarm, or the "Send now" button when [manual] is true. A manual send goes
     * out immediately, ignores the allowed sending times (the person is pressing the button) and leaves
     * the timetable untouched. For an alarm, the next alarm is armed before anything else so one failure
     * cannot break the chain.
     */
    fun run(context: Context, id: String, manual: Boolean) {
        val app = context.applicationContext
        var schedule = ScheduleStore.get(app, id) ?: return
        val dueAt = schedule.nextRun
        if (manual) {
            deliver(app, schedule, "Scheduled message (send now)", 0L)
            return
        }
        if (!schedule.enabled) return
        val next = schedule.nextRunAfter(schedule.nextRun, System.currentTimeMillis())
        val finished = schedule.runLimit > 0 && schedule.runCount + 1 >= schedule.runLimit
        schedule = ScheduleStore.update(app, id) {
            val counted = it.copy(runCount = it.runCount + 1)
            if (next == null || finished) counted.copy(enabled = false) else counted.copy(nextRun = next)
        } ?: return
        armChain(app, schedule)
        val skipped = if (schedule.isTest && next != null && schedule.intervalMinutes > 0L) {
            ScheduleTestLogic.skippedSlots(dueAt, next, schedule.intervalMinutes * 60_000L)
        } else {
            0
        }

        val now = System.currentTimeMillis()
        val settings = SendWindowStore.load(app)
        // The reschedule test is about Android's alarm handling, so it ignores the allowed sending times.
        if (!schedule.isTest && !SendWindow.isAllowed(settings, now)) {
            holdOrAbort(app, schedule, settings, now, "Scheduled message")
            return
        }
        // A normal send also covers anything that was waiting for a retry.
        if (schedule.retryAt > 0L) {
            schedule = ScheduleStore.update(app, id) { it.copy(retryAt = 0L) } ?: return
            armRetry(app, schedule)
        }
        if (schedule.isTest) deliverTest(app, schedule, dueAt, skipped)
        else deliver(app, schedule, "Scheduled message", dueAt)
    }

    /** One run of the reschedule test: send, then record how late Android let the alarm fire. */
    private fun deliverTest(app: Context, schedule: Schedule, dueAt: Long, skippedSlots: Int) {
        val masked = ContactBook.masked(schedule.number)
        val body = schedule.template.replace("{n}", schedule.runCount.toString()).replace("{time}", clockTime(dueAt))
        val firedAt = System.currentTimeMillis()
        val result = SmsSender.send(app, schedule.number, body, schedule.sim, SendMode.AUTO, "schedule-test")
        val status = if (result.ok) "Submitted on ${result.simLabel}" else "Failed: ${result.error}"
        val idle = Reliability.deviceIdle(app)
        val bucket = Reliability.standbyBucketName(app)
        ScheduleTestLog.add(app, schedule.id, TestRunRecord(schedule.runCount, dueAt, firedAt, status, skippedSlots, idle, bucket))
        val late = firedAt - dueAt
        val timing = if (late > ScheduleTestLogic.ON_TIME_LEEWAY_MS) "${ScheduleTestLogic.duration(late)} late" else "on time"
        val lost = if (skippedSlots > 0) ", $skippedSlots slot(s) skipped" else ""
        GatewayLog.append(app, "Schedule test #${schedule.runCount} to $masked: $timing$lost (${if (idle) "Doze" else "awake"}, ${bucket.ifBlank { "bucket ?" }}); $status")
        ScheduleStore.update(app, schedule.id) { it.copy(lastRun = firedAt, lastStatus = status) }
        ScheduleNotifier.show(app, "Schedule test #${schedule.runCount}: $timing", "To $masked \u00b7 $status")
    }

    /** Handles the one-off retry alarm for a send that was held outside the allowed sending times. */
    fun runRetry(context: Context, id: String) {
        val app = context.applicationContext
        var schedule = ScheduleStore.get(app, id) ?: return
        val dueAt = schedule.retryAt
        if (dueAt <= 0L) return // cancelled (paused, deleted, or already covered by a regular send)
        schedule = ScheduleStore.update(app, id) { it.copy(retryAt = 0L) } ?: return

        val now = System.currentTimeMillis()
        val settings = SendWindowStore.load(app)
        if (!SendWindow.isAllowed(settings, now)) {
            // The settings changed since the send was held, or the alarm came late past the window.
            holdOrAbort(app, schedule, settings, now, "Scheduled message (retry)")
            return
        }
        deliver(app, schedule, "Scheduled message (retry)", dueAt)
    }

    /** A send came due outside the allowed sending times: abort it, or hold it for the next allowed time. */
    private fun holdOrAbort(app: Context, schedule: Schedule, settings: SendWindowSettings, now: Long, kind: String) {
        val masked = ContactBook.masked(schedule.number)
        val who = (ContactBook.realName(app, schedule.number) ?: schedule.nickname.ifBlank { null }) ?: masked

        if (settings.behaviour == BlockedBehaviour.RETRY) {
            if (schedule.retryAt > now) {
                // One held send per schedule: later occurrences collapse into it instead of piling up.
                GatewayLog.append(app, "$kind to $masked is outside allowed sending times; already waiting to retry ${dayTime(schedule.retryAt)}")
                return
            }
            val next = SendWindow.nextAllowed(settings, now)
            if (next != null) {
                val updated = ScheduleStore.update(app, schedule.id) {
                    it.copy(retryAt = next, lastRun = now, lastStatus = "Held: outside allowed sending times; retry ${dayTime(next)}")
                } ?: return
                armRetry(app, updated)
                GatewayLog.append(app, "$kind to $masked held: outside allowed sending times; will retry ${dayTime(next)}")
                ScheduleNotifier.show(app, "Scheduled SMS held", "To $who ($masked) · outside allowed sending times; will retry ${dayTime(next)}")
                return
            }
        }

        val reason = if (settings.behaviour == BlockedBehaviour.RETRY) {
            "no allowed sending times are configured"
        } else {
            "outside allowed sending times"
        }
        ScheduleStore.update(app, schedule.id) { it.copy(lastRun = now, lastStatus = "Aborted: $reason") }
        GatewayLog.append(app, "$kind to $masked aborted: $reason")
        ScheduleNotifier.show(app, "Scheduled SMS not sent", "To $who ($masked) · $reason")
    }

    /** Sends the message now (no window check), then records the outcome, log entry and notification. */
    private fun deliver(app: Context, schedule: Schedule, kind: String, dueAt: Long) {
        val masked = ContactBook.masked(schedule.number)
        val name = ContactBook.realName(app, schedule.number) ?: schedule.nickname.ifBlank { null }
        val who = name ?: masked
        // Makes Android's alarm throttling visible in the log instead of looking like random flakiness.
        val lateMs = if (dueAt > 0L) System.currentTimeMillis() - dueAt else 0L
        val lateNote = if (lateMs > 120_000L) " (due ${clockTime(dueAt)}, fired ${describeDelay(lateMs)} late)" else ""

        val status: String
        if (MessageTemplate.usesName(schedule.template) && name == null) {
            status = "Failed: template uses {name} but the contact has no nickname"
            GatewayLog.append(app, "$kind to $masked failed: $status$lateNote")
        } else {
            val body = MessageTemplate.render(schedule.template, name.orEmpty())
            val result = SmsSender.send(app, schedule.number, body, schedule.sim, SendMode.AUTO, "scheduled")
            if (result.ok) {
                status = "Submitted on ${result.simLabel}"
                GatewayLog.append(app, "$kind to $masked submitted on ${result.simLabel} (${result.segments} segment(s)); waiting for Android callback$lateNote")
            } else {
                status = "Failed: ${result.error}"
                GatewayLog.append(app, "$kind to $masked failed: ${result.error}$lateNote")
            }
        }

        ScheduleStore.update(app, schedule.id) { it.copy(lastRun = System.currentTimeMillis(), lastStatus = status) }
        val ok = status.startsWith("Submitted")
        ScheduleNotifier.show(
            app,
            if (ok) "Scheduled SMS sent" else "Scheduled SMS failed",
            if (ok) "To $who ($masked) · ${status.removePrefix("Submitted on ")}" else "To $who ($masked) · ${status.removePrefix("Failed: ")}"
        )
    }
}

private fun clockTime(millis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))

private fun dayTime(millis: Long): String =
    SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(millis))

private fun describeDelay(millis: Long): String {
    val minutes = millis / 60_000L
    return if (minutes < 60) "${minutes}m" else "${minutes / 60}h ${minutes % 60}m"
}

/** Receives the schedule alarms (regular and retry) and sends the message. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Scheduler.EXTRA_ID) ?: return
        when (intent.action) {
            Scheduler.ACTION_FIRE -> Scheduler.run(context, id, manual = false)
            Scheduler.ACTION_RETRY -> Scheduler.runRetry(context, id)
        }
    }
}

/** Re-creates alarms after a reboot or an app update, when Android discards them. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Scheduler.rearmAll(context)
                ReminderScheduler.rearm(context)
                SummaryScheduler.arm(context)
                HeartbeatScheduler.arm(context, inMs = 60_000L)
                ReportSender.flushAsync(context) // anything that was waiting when the phone went off
            }
        }
    }
}

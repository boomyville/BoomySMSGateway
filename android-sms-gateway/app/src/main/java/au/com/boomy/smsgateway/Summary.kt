package au.com.boomy.smsgateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale

/** Everything the daily summary text lets the user change. */
data class SummarySettings(
    val enabled: Boolean = false,
    /** The one staff mobile that receives the summary. */
    val number: String = "",
    val minuteOfDay: Int = 10 * 60,
    /** 0 = summarise today's appointments, 1 = tomorrow's. */
    val dayOffset: Int = 0,
    /** On by default: nothing is texted until the person has looked at a preview and turned this off. */
    val dryRun: Boolean = true
)

/** Pure rules (no Android classes) for what the summary says. Only a time and a first name per appointment. */
object SummaryRules {
    const val MAX_LINES = 60

    private fun startOf(a: ApiAppointment): OffsetDateTime? = try { OffsetDateTime.parse(a.start) } catch (_: Exception) { null }

    /** Earliest first. Appointments with an unreadable time go last. */
    fun ordered(appointments: List<ApiAppointment>): List<ApiAppointment> =
        appointments.sortedWith(compareBy({ startOf(it)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE }, { it.id }))

    /** Just the first name, with control characters and stray symbols removed so one odd name cannot wreck the text. */
    fun safeFirstName(fullName: String): String {
        val first = ReminderRules.firstName(fullName)
        val cleaned = first.filter { it.isLetterOrDigit() || it in "'-." }.take(20)
        return cleaned.ifBlank { "(no name)" }
    }

    fun heading(date: LocalDate): String =
        "${date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${date.dayOfMonth} ${date.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"

    /**
     * The message. [reportedTotal] is how many appointments the website says there are; when that is more than was
     * received the text says the list is cut off, rather than quietly under-counting.
     */
    fun body(date: LocalDate, appointments: List<ApiAppointment>, reportedTotal: Int = appointments.size): String {
        if (appointments.isEmpty() && reportedTotal == 0) return "Appointments ${heading(date)}: none booked."
        val sorted = ordered(appointments)
        val shown = sorted.take(MAX_LINES)
        val count = maxOf(reportedTotal, sorted.size)
        val sb = StringBuilder("Appointments ${heading(date)} ($count):")
        for (a in shown) sb.append('\n').append(ReminderRules.timeText(a.start)).append(' ').append(safeFirstName(a.customerName))
        if (count > shown.size) sb.append("\n+${count - shown.size} more not listed")
        return sb.toString()
    }
}

object SummaryStore {
    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun load(context: Context): SummarySettings {
        val p = prefs(context)
        val d = SummarySettings()
        return SummarySettings(
            enabled = p.getBoolean("sum_enabled", d.enabled),
            number = p.getString("sum_number", d.number).orEmpty(),
            minuteOfDay = p.getInt("sum_minute", d.minuteOfDay).coerceIn(0, 24 * 60 - 1),
            dayOffset = p.getInt("sum_offset", d.dayOffset).coerceIn(0, 1),
            dryRun = p.getBoolean("sum_dry", d.dryRun)
        )
    }

    fun save(context: Context, s: SummarySettings) {
        prefs(context).edit()
            .putBoolean("sum_enabled", s.enabled).putString("sum_number", s.number)
            .putInt("sum_minute", s.minuteOfDay).putInt("sum_offset", s.dayOffset).putBoolean("sum_dry", s.dryRun)
            .apply()
    }

    /** The day (yyyy-MM-dd) the last summary text went out for, so an automatic run never sends the same day twice. */
    fun lastSentDate(context: Context): String = prefs(context).getString("sum_last_sent_date", "").orEmpty()
    fun lastSentAt(context: Context): Long = prefs(context).getLong("sum_last_sent_at", 0L)
    fun markSent(context: Context, date: String) =
        prefs(context).edit().putString("sum_last_sent_date", date).putLong("sum_last_sent_at", System.currentTimeMillis()).apply()

    fun retryTarget(context: Context): String = prefs(context).getString("sum_retry_target", "").orEmpty()
    fun retryAttempts(context: Context): Int = prefs(context).getInt("sum_retry_attempts", 0)
    fun setRetry(context: Context, target: String, attempts: Int) =
        prefs(context).edit().putString("sum_retry_target", target).putInt("sum_retry_attempts", attempts).apply()

    fun lastRun(context: Context): String = prefs(context).getString("sum_last_run", "").orEmpty()
    fun setLastRun(context: Context, value: String) = prefs(context).edit().putString("sum_last_run", value).apply()
}

/** REMOTE is a run the website asked for: it leaves the schedule alone but obeys Safe sending times and the once-a-day rule. */
enum class SummaryTrigger { SCHEDULED, RETRY, MANUAL_SEND, REMOTE }

/** The outcome of looking at a day without sending anything. */
sealed class SummaryPreview {
    data class Ready(val date: LocalDate, val text: String) : SummaryPreview()
    data class Failed(val message: String) : SummaryPreview()
}

/**
 * Texts one staff member a list of the day's appointments. Automatic runs obey Safe sending times and send each
 * day at most once; the manual button does neither, because a person is pressing it.
 */
object SummaryRunner {
    private const val MAX_RETRIES = 3
    private const val RETRY_DELAY_MS = 15L * 60 * 1000
    private val lock = Any()

    fun targetFor(settings: SummarySettings): LocalDate = LocalDate.now().plusDays(settings.dayOffset.toLong())

    fun runAsync(context: Context, trigger: SummaryTrigger, finished: (() -> Unit)? = null) {
        val app = context.applicationContext
        Thread {
            try {
                run(app, trigger)
            } catch (e: Exception) {
                GatewayLog.append(app, "Daily summary crashed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                finished?.invoke()
            }
        }.start()
    }

    /** Fetches the day and builds the text. Sends nothing. Blocking. */
    fun preview(app: Context, date: LocalDate = targetFor(SummaryStore.load(app))): SummaryPreview {
        val url = ReminderStore.load(app).serverUrl
        return when (val r = GatewayClient.fetch(app, url, date.toString(), date.toString(), null)) {
            is FetchResult.Failed -> SummaryPreview.Failed(r.message)
            is FetchResult.Ok -> SummaryPreview.Ready(date, SummaryRules.body(date, r.appointments, r.total))
        }
    }

    fun run(app: Context, trigger: SummaryTrigger) = synchronized(lock) { runLocked(app, trigger) }

    private fun runLocked(app: Context, trigger: SummaryTrigger) {
        val settings = SummaryStore.load(app)
        val remote = trigger == SummaryTrigger.REMOTE
        val manual = trigger == SummaryTrigger.MANUAL_SEND || remote
        val savedTarget = SummaryStore.retryTarget(app)
        val target = if (trigger == SummaryTrigger.RETRY && savedTarget.isNotBlank()) {
            try { LocalDate.parse(savedTarget) } catch (_: Exception) { targetFor(settings) }
        } else {
            targetFor(settings)
        }
        val dry = settings.dryRun
        val label = if (dry) "Daily summary (dry run)" else "Daily summary"

        val number = ReminderRules.smsNumber(settings.number)
        if (number == null) {
            finish(app, label, "no valid summary mobile number is set", notify = true)
            return
        }

        if (remote) {
            if (!SendWindow.isAllowed(SendWindowStore.load(app), System.currentTimeMillis())) {
                finish(app, label, "not run: outside allowed sending times", notify = false)
                return
            }
            if (!dry && SummaryStore.lastSentDate(app) == target.toString()) {
                finish(app, label, "not sent: the summary for $target was already sent today", notify = false)
                return
            }
        }

        if (!manual) {
            val now = System.currentTimeMillis()
            val window = SendWindowStore.load(app)
            if (!SendWindow.isAllowed(window, now)) {
                holdOrAbort(app, window, now, target, label)
                return
            }
            if (!dry && SummaryStore.lastSentDate(app) == target.toString()) {
                settle(app)
                GatewayLog.append(app, "$label: already sent for $target; nothing to do")
                return
            }
        }

        GatewayLog.append(app, "$label: checking appointments on $target")
        when (val p = preview(app, target)) {
            is SummaryPreview.Failed -> {
                finish(app, label, "failed: ${p.message}", notify = true)
                if (!manual) scheduleRetry(app, target, label)
            }
            is SummaryPreview.Ready -> {
                if (!manual) settle(app)
                val masked = ContactBook.masked(number)
                if (dry) {
                    GatewayLog.append(app, "$label: WOULD text $masked:\n${p.text}")
                    finish(app, label, "dry run, would text $masked (${p.text.lines().size - 1} line(s))", notify = false)
                    return
                }
                val outcome = SmsSender.send(app, number, p.text, ReminderStore.load(app).sim, SendMode.AUTO, "summary")
                if (outcome.ok) {
                    SummaryStore.markSent(app, target.toString())
                    GatewayLog.append(app, "$label: submitted to $masked on ${outcome.simLabel} (${outcome.segments} segment(s)); waiting for Android callback")
                    finish(app, label, "sent to $masked for $target", notify = true)
                } else {
                    finish(app, label, "failed to send: ${outcome.error}", notify = true)
                    if (!manual) scheduleRetry(app, target, label)
                }
            }
        }
    }

    /** An automated run that got as far as working clears any held or failed run. */
    private fun settle(app: Context) {
        SummaryStore.setRetry(app, "", 0)
        SummaryScheduler.cancelRetry(app)
    }

    private fun finish(app: Context, label: String, result: String, notify: Boolean) {
        GatewayLog.append(app, "$label: $result")
        SummaryStore.setLastRun(app, "${stamp(System.currentTimeMillis())} $result")
        if (notify) ScheduleNotifier.show(app, "Daily summary", result)
    }

    private fun holdOrAbort(app: Context, window: SendWindowSettings, now: Long, target: LocalDate, label: String) {
        if (window.behaviour == BlockedBehaviour.RETRY) {
            val next = SendWindow.nextAllowed(window, now)
            if (next != null) {
                SummaryStore.setRetry(app, target.toString(), SummaryStore.retryAttempts(app))
                SummaryScheduler.armRetry(app, next)
                finish(app, label, "held: outside allowed sending times; will retry ${stamp(next)}", notify = true)
                return
            }
        }
        finish(app, label, "aborted: outside allowed sending times", notify = true)
    }

    /** Network or send trouble at the usual time: try again a few times, 15 minutes apart. */
    private fun scheduleRetry(app: Context, target: LocalDate, label: String) {
        val attempts = SummaryStore.retryAttempts(app) + 1
        if (attempts > MAX_RETRIES) {
            SummaryStore.setRetry(app, "", 0)
            GatewayLog.append(app, "$label: giving up for $target after $MAX_RETRIES retries")
            return
        }
        SummaryStore.setRetry(app, target.toString(), attempts)
        val at = System.currentTimeMillis() + RETRY_DELAY_MS
        SummaryScheduler.armRetry(app, at)
        GatewayLog.append(app, "$label: will try again at ${stamp(at)} (attempt $attempts of $MAX_RETRIES)")
    }

    private fun stamp(millis: Long): String = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(millis))
}

/** The daily alarm and a single retry alarm. */
object SummaryScheduler {
    const val ACTION_DAILY = "au.com.boomy.smsgateway.SUMMARY_DAILY"
    const val ACTION_RETRY = "au.com.boomy.smsgateway.SUMMARY_RETRY"
    private const val CODE_DAILY = 7201
    private const val CODE_RETRY = 7202

    private fun pending(context: Context, retry: Boolean): PendingIntent = PendingIntent.getBroadcast(
        context,
        if (retry) CODE_RETRY else CODE_DAILY,
        Intent(context, SummaryAlarmReceiver::class.java).setAction(if (retry) ACTION_RETRY else ACTION_DAILY),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Sets the daily alarm from the saved settings, or clears it when the summary is off. */
    fun arm(context: Context) {
        val s = SummaryStore.load(context)
        val pi = pending(context, retry = false)
        if (s.enabled) {
            Scheduler.setAlarm(context, ReminderScheduler.nextOccurrence(s.minuteOfDay, System.currentTimeMillis()), pi)
        } else {
            context.getSystemService(AlarmManager::class.java)?.cancel(pi)
            cancelRetry(context)
        }
    }

    fun nextRun(context: Context): Long? {
        val s = SummaryStore.load(context)
        return if (s.enabled) ReminderScheduler.nextOccurrence(s.minuteOfDay, System.currentTimeMillis()) else null
    }

    fun armRetry(context: Context, at: Long) = Scheduler.setAlarm(context, at, pending(context, retry = true))

    fun cancelRetry(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pending(context, retry = true))
    }
}

class SummaryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val settings = SummaryStore.load(app)
        when (intent.action) {
            SummaryScheduler.ACTION_DAILY -> {
                SummaryScheduler.arm(app) // tomorrow's first, so one failure never breaks the chain
                if (!settings.enabled) return
                SummaryStore.setRetry(app, "", 0)
                runWithoutBlocking(app, SummaryTrigger.SCHEDULED)
            }
            SummaryScheduler.ACTION_RETRY -> {
                if (!settings.enabled) return
                runWithoutBlocking(app, SummaryTrigger.RETRY)
            }
        }
    }

    private fun runWithoutBlocking(app: Context, trigger: SummaryTrigger) {
        val pending = goAsync()
        SummaryRunner.runAsync(app, trigger) { pending.finish() }
    }
}

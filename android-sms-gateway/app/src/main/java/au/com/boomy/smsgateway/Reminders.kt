package au.com.boomy.smsgateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** REMOTE is a run the website asked for: like a manual run it leaves the schedule alone, but unlike one it obeys Safe sending times. */
enum class ReminderTrigger { SCHEDULED, RETRY, MANUAL_SEND, MANUAL_DRY_RUN, REMOTE }

/**
 * Fetches the appointments for one day from the website and texts a reminder for each.
 *
 * Automated runs (the daily alarm and its retries) obey the "Safe sending times" rules. The two manual
 * buttons do not, because a person is pressing them. Every run is idempotent: an appointment that has been
 * reminded is remembered, so retries and repeated button presses never text the same person twice.
 */
object ReminderRunner {
    private const val MAX_PER_RUN = 100
    private const val MAX_FETCH_RETRIES = 3
    private const val FETCH_RETRY_DELAY_MS = 15L * 60 * 1000

    /** Runs on a background thread so it is safe to call from the UI or from a receiver. */
    fun runAsync(context: Context, trigger: ReminderTrigger, finished: (() -> Unit)? = null) {
        val app = context.applicationContext
        Thread {
            try {
                run(app, trigger)
            } catch (e: Exception) {
                GatewayLog.append(app, "Appointment reminders crashed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                finished?.invoke()
            }
        }.start()
    }

    private fun targetFor(settings: ReminderSettings): LocalDate = LocalDate.now().plusDays(settings.dayOffset.toLong())

    private val runLock = Any()

    /** One run at a time, so a button press racing an alarm can never text the same person twice. */
    fun run(app: Context, trigger: ReminderTrigger) = synchronized(runLock) { runLocked(app, trigger) }

    private fun runLocked(app: Context, trigger: ReminderTrigger) {
        val settings = ReminderStore.load(app)
        val remote = trigger == ReminderTrigger.REMOTE
        val manual = trigger == ReminderTrigger.MANUAL_SEND || trigger == ReminderTrigger.MANUAL_DRY_RUN || remote
        val dry = trigger == ReminderTrigger.MANUAL_DRY_RUN || settings.dryRun

        // A retry works on the day it was held for, not on "tomorrow" relative to when it finally runs.
        val savedTarget = ReminderStore.retryTarget(app)
        val target: LocalDate = if (trigger == ReminderTrigger.RETRY && savedTarget.isNotBlank()) {
            try { LocalDate.parse(savedTarget) } catch (_: Exception) { targetFor(settings) }
        } else {
            targetFor(settings)
        }
        val label = if (dry) "Appointment reminders (dry run)" else "Appointment reminders"

        if (remote && !SendWindow.isAllowed(SendWindowStore.load(app), System.currentTimeMillis())) {
            // Nothing is held or rescheduled: the person can press the button again at a better time.
            val text = "not run: outside allowed sending times"
            GatewayLog.append(app, "$label $text")
            ReminderStore.setLastRun(app, "${stamp()} $text")
            return
        }
        if (!manual) {
            val now = System.currentTimeMillis()
            val window = SendWindowStore.load(app)
            if (!SendWindow.isAllowed(window, now)) {
                holdOrAbort(app, window, now, target, label)
                return
            }
        }

        val pilot = settings.pilotMobile.trim().ifBlank { null }
        val scope = if (pilot != null) " for the pilot mobile only" else ""
        GatewayLog.append(app, "$label: checking appointments on $target$scope")
        when (val result = GatewayClient.fetch(app, settings.serverUrl, target.toString(), target.toString(), pilot)) {
            is FetchResult.Failed -> {
                GatewayLog.append(app, "$label failed: ${result.message}")
                ReminderStore.setLastRun(app, "${stamp()} failed: ${result.message}")
                ScheduleNotifier.show(app, "Appointment reminders failed", result.message)
                if (!manual) scheduleFetchRetry(app, target)
            }
            is FetchResult.Ok -> {
                if (!manual) {
                    // Only an automated run settles a held or failed run. A manual check must not cancel it.
                    ReminderStore.setRetryTarget(app, "")
                    ReminderStore.setRetryAttempts(app, 0)
                    ReminderScheduler.cancelRetry(app)
                }
                deliver(app, settings, result, pilot, target, dry, label)
            }
        }
    }

    private fun deliver(app: Context, settings: ReminderSettings, result: FetchResult.Ok, pilot: String?, target: LocalDate, dry: Boolean, label: String) {
        if (result.total > result.appointments.size) {
            GatewayLog.append(app, "$label: the server has ${result.total} appointments but only ${result.appointments.size} were returned; the rest are not reminded")
        }
        val plan = ReminderRules.plan(result.appointments, pilot, ReminderStore.sentKeys(app), System.currentTimeMillis())
        var sent = 0
        var failed = 0
        val skipped = HashMap<SkipReason, Int>()

        for (decision in plan) {
            val a = decision.appointment
            val skip = decision.skip
            val masked = ContactBook.masked(a.mobile)
            if (skip != null) {
                skipped[skip] = (skipped[skip] ?: 0) + 1
                // A customer not matching the pilot number is not worth a log line each.
                if (skip != SkipReason.NOT_PILOT) GatewayLog.append(app, "$label: skipped ${ReminderRules.firstName(a.customerName)} ($masked): ${skip.label}")
                continue
            }
            if (sent + failed >= MAX_PER_RUN) {
                GatewayLog.append(app, "$label: stopped after $MAX_PER_RUN messages (safety limit); run again to continue")
                break
            }
            val number = ReminderRules.smsNumber(a.mobile) ?: continue
            val body = ReminderRules.render(settings.template, a)
            if (dry) {
                sent++
                GatewayLog.append(app, "$label: WOULD text ${ReminderRules.firstName(a.customerName)} ($masked) at ${ReminderRules.timeText(a.start)}: $body")
                continue
            }
            val outcome = SmsSender.send(app, number, body, settings.sim, SendMode.AUTO, "reminder", ReportKey(a.id, a.start))
            if (outcome.ok) {
                sent++
                ReminderStore.markSent(app, ReminderRules.ledgerKey(a))
                GatewayLog.append(app, "$label: ${ReminderRules.firstName(a.customerName)} ($masked) ${ReminderRules.timeText(a.start)} submitted on ${outcome.simLabel} (${outcome.segments} segment(s)); waiting for Android callback")
            } else {
                failed++
                GatewayLog.append(app, "$label: ${ReminderRules.firstName(a.customerName)} ($masked) failed: ${outcome.error}")
                ReportTracker.submitFailed(app, ReportKey(a.id, a.start), outcome.code ?: "other")
            }
        }

        val skippedText = if (skipped.isEmpty()) "" else ", skipped " + skipped.entries.joinToString(", ") { "${it.value} ${it.key.label}" }
        val verb = if (dry) "would send" else "sent"
        val summary = "${plan.size} appointment(s) on $target: $verb $sent, failed $failed$skippedText"
        GatewayLog.append(app, "$label: $summary")
        ReminderStore.setLastRun(app, "${stamp()} $summary")
        ReportSender.flushAsync(app)
        ScheduleNotifier.show(app, if (failed > 0) "Appointment reminders: some failed" else "Appointment reminders", summary)
    }

    /** An automated run came due outside the allowed sending times. */
    private fun holdOrAbort(app: Context, window: SendWindowSettings, now: Long, target: LocalDate, label: String) {
        if (window.behaviour == BlockedBehaviour.RETRY) {
            val next = SendWindow.nextAllowed(window, now)
            if (next != null) {
                ReminderStore.setRetryTarget(app, target.toString())
                ReminderScheduler.armRetry(app, next)
                val text = "outside allowed sending times; will retry ${dayTime(next)}"
                GatewayLog.append(app, "$label held: $text")
                ReminderStore.setLastRun(app, "${stamp()} held: $text")
                ScheduleNotifier.show(app, "Appointment reminders held", text)
                return
            }
        }
        val reason = if (window.behaviour == BlockedBehaviour.RETRY) "no allowed sending times are configured" else "outside allowed sending times"
        GatewayLog.append(app, "$label aborted: $reason")
        ReminderStore.setLastRun(app, "${stamp()} aborted: $reason")
        ScheduleNotifier.show(app, "Appointment reminders not sent", reason)
    }

    /** Network trouble at the usual time: try again a few times, 15 minutes apart. */
    private fun scheduleFetchRetry(app: Context, target: LocalDate) {
        val attempts = ReminderStore.retryAttempts(app) + 1
        if (attempts > MAX_FETCH_RETRIES) {
            ReminderStore.setRetryAttempts(app, 0)
            ReminderStore.setRetryTarget(app, "")
            GatewayLog.append(app, "Appointment reminders: giving up for $target after $MAX_FETCH_RETRIES retries")
            return
        }
        ReminderStore.setRetryAttempts(app, attempts)
        ReminderStore.setRetryTarget(app, target.toString())
        val at = System.currentTimeMillis() + FETCH_RETRY_DELAY_MS
        ReminderScheduler.armRetry(app, at)
        GatewayLog.append(app, "Appointment reminders: will try again at ${dayTime(at)} (attempt $attempts of $MAX_FETCH_RETRIES)")
    }

    private fun stamp(): String = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date())
    private fun dayTime(millis: Long): String = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(millis))
}

/** The daily alarm (at the chosen time) and a single retry alarm. */
object ReminderScheduler {
    const val ACTION_DAILY = "au.com.boomy.smsgateway.REMINDERS_DAILY"
    const val ACTION_RETRY = "au.com.boomy.smsgateway.REMINDERS_RETRY"
    private const val CODE_DAILY = 7001
    private const val CODE_RETRY = 7002

    private fun pending(context: Context, retry: Boolean): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).setAction(if (retry) ACTION_RETRY else ACTION_DAILY)
        return PendingIntent.getBroadcast(
            context,
            if (retry) CODE_RETRY else CODE_DAILY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** The next time the clock shows [minuteOfDay] that is strictly after [after]. */
    fun nextOccurrence(minuteOfDay: Int, after: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = after
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= after) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    /** Sets the daily alarm from the saved settings, or clears it when reminders are off. */
    fun arm(context: Context) {
        val settings = ReminderStore.load(context)
        val pi = pending(context, retry = false)
        if (settings.enabled) {
            Scheduler.setAlarm(context, nextOccurrence(settings.minuteOfDay, System.currentTimeMillis()), pi)
        } else {
            context.getSystemService(AlarmManager::class.java)?.cancel(pi)
            cancelRetry(context)
        }
    }

    fun armRetry(context: Context, at: Long) = Scheduler.setAlarm(context, at, pending(context, retry = true))

    fun cancelRetry(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pending(context, retry = true))
    }

    /** Alarms are lost on reboot or update. A run missed while the phone was off is skipped, not sent late. */
    fun rearm(context: Context) = arm(context)
}

/** Receives the daily and retry alarms. */
class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val settings = ReminderStore.load(app)
        when (intent.action) {
            ReminderScheduler.ACTION_DAILY -> {
                ReminderScheduler.arm(app) // next day first, so one failure never breaks the chain
                if (!settings.enabled) return
                ReminderStore.setRetryAttempts(app, 0)
                ReminderStore.setRetryTarget(app, "")
                runWithoutBlocking(app, ReminderTrigger.SCHEDULED)
            }
            ReminderScheduler.ACTION_RETRY -> {
                if (!settings.enabled) return
                runWithoutBlocking(app, ReminderTrigger.RETRY)
            }
        }
    }

    private fun runWithoutBlocking(app: Context, trigger: ReminderTrigger) {
        // goAsync keeps the process alive while the background thread talks to the server.
        val pending = goAsync()
        ReminderRunner.runAsync(app, trigger) { pending.finish() }
    }
}

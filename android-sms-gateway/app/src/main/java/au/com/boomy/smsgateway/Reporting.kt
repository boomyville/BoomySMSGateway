package au.com.boomy.smsgateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings and last results for telling the website how this phone is doing. */
object StatusStore {
    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    /** On by default: a phone that texts patients should be watched. Needs the site's "Allow status reports" (on for new devices). */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean("status_enabled", true)
    fun setEnabled(context: Context, value: Boolean) = prefs(context).edit().putBoolean("status_enabled", value).apply()

    fun lastHeartbeatAt(context: Context): Long = prefs(context).getLong("hb_last_at", 0L)
    fun lastHeartbeatOk(context: Context): Boolean = prefs(context).getBoolean("hb_last_ok", false)
    fun lastHeartbeatText(context: Context): String = prefs(context).getString("hb_last_text", "").orEmpty()

    /** Returns true when the outcome text differs from the previous one, so the log only records changes. */
    fun setHeartbeat(context: Context, ok: Boolean, text: String): Boolean {
        val changed = lastHeartbeatText(context) != text || lastHeartbeatOk(context) != ok
        prefs(context).edit().putLong("hb_last_at", System.currentTimeMillis()).putBoolean("hb_last_ok", ok).putString("hb_last_text", text).apply()
        return changed
    }

    /** How often the phone checks in, and so how often the website can hand it a job (1 to 60 minutes). */
    val INTERVAL_CHOICES = listOf(1, 2, 5, 10, 15, 30, 60)
    const val DEFAULT_INTERVAL = 5
    fun intervalMinutes(context: Context): Int = prefs(context).getInt("hb_interval_min", DEFAULT_INTERVAL).coerceIn(1, 60)
    fun setIntervalMinutes(context: Context, value: Int) = prefs(context).edit().putInt("hb_interval_min", value.coerceIn(1, 60)).apply()

    /** Whether the masked phone log goes to the website. On by default. */
    fun uploadLogs(context: Context): Boolean = prefs(context).getBoolean("log_upload", true)
    fun setUploadLogs(context: Context, value: Boolean) = prefs(context).edit().putBoolean("log_upload", value).apply()
    fun logMarker(context: Context): String = prefs(context).getString("log_marker", "").orEmpty()
    fun setLogMarker(context: Context, value: String) = prefs(context).edit().putString("log_marker", value).apply()
    fun lastLogUploadText(context: Context): String = prefs(context).getString("log_upload_text", "").orEmpty()
    fun setLogUploadText(context: Context, value: String) = prefs(context).edit().putString("log_upload_text", value).apply()

    fun handledCommands(context: Context): String = prefs(context).getString("cmd_handled", "").orEmpty()
    fun setHandledCommands(context: Context, value: String) = prefs(context).edit().putString("cmd_handled", value).apply()
    fun commandText(context: Context): String = prefs(context).getString("cmd_last_text", "").orEmpty()
    fun setCommandText(context: Context, value: String) = prefs(context).edit().putString("cmd_last_text", value).apply()

    fun lastReportText(context: Context): String = prefs(context).getString("rep_last_text", "").orEmpty()
    fun setReportText(context: Context, text: String) = prefs(context).edit().putString("rep_last_text", text).apply()
}

/**
 * Remembers where each reminder's text has got to and queues the website reports that come out of it.
 * The queue is saved, so reports survive a reboot or a week without signal and go out when the phone can reach the site.
 */
object ReportTracker {
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    private fun nowSeconds(context: Context): Long =
        System.currentTimeMillis() / 1000 + prefs(context).getLong("api_clock_offset", 0L)

    fun begin(context: Context, key: ReportKey, parts: Int) = synchronized(lock) {
        val states = readStates(context)
        states.put(key.text, ReportCodec.stateToJson(ReportLogic.begin(parts), nowSeconds(context)))
        prune(states, nowSeconds(context))
        prefs(context).edit().putString("report_states", states.toString()).apply()
    }

    fun onSent(context: Context, key: ReportKey, part: Int, ok: Boolean, code: String) =
        apply(context, key) { ReportLogic.onSent(it, part, ok, code) }

    fun onDelivery(context: Context, key: ReportKey, part: Int, verdict: DeliveryVerdict) =
        apply(context, key) { ReportLogic.onDelivery(it, part, verdict) }

    /** The text never reached Android (no permission, SIM missing, exception). */
    fun submitFailed(context: Context, key: ReportKey, code: String) =
        apply(context, key, createIfMissing = true) { ReportLogic.onSubmitFailed(it, code) }

    private fun apply(context: Context, key: ReportKey, createIfMissing: Boolean = false, rule: (MessageState) -> Transition) = synchronized(lock) {
        val states = readStates(context)
        val saved = states.optJSONObject(key.text)
        if (saved == null && !createIfMissing) return@synchronized // not one of ours, or too old
        val t = rule(saved?.let { ReportCodec.stateFromJson(it) } ?: ReportLogic.begin(1))
        val now = nowSeconds(context)
        states.put(key.text, ReportCodec.stateToJson(t.state, now))
        prefs(context).edit().putString("report_states", states.toString()).apply()
        if (t.status != null) {
            val event = ReportEvent(key.appointmentId, key.start, t.status, t.detail, now)
            val queue = ReportLogic.enqueue(ReportCodec.queueFromText(prefs(context).getString("report_outbox", null)), event)
            prefs(context).edit().putString("report_outbox", ReportCodec.queueToText(queue)).apply()
            // A failed send is not a reminder that went out, so let the next run try again. A failed delivery is
            // different: the text may well have arrived, so it is not resent automatically.
            if (t.status == "failed" && t.detail != "delivery_failed") ReminderStore.unmarkSent(context, key.text)
            GatewayLog.append(context, "Reminder ${describe(key)}: ${t.status}${t.detail?.let { " ($it)" } ?: ""}")
        }
    }

    private fun describe(key: ReportKey) = "#${key.appointmentId}"

    fun queue(context: Context): List<ReportEvent> = synchronized(lock) {
        ReportCodec.queueFromText(prefs(context).getString("report_outbox", null))
    }

    fun pendingCount(context: Context): Int = queue(context).size

    fun removeAnswered(context: Context, sent: List<ReportEvent>, answered: Set<Int>) = synchronized(lock) {
        val left = ReportLogic.remaining(ReportCodec.queueFromText(prefs(context).getString("report_outbox", null)), sent, answered)
        prefs(context).edit().putString("report_outbox", ReportCodec.queueToText(left)).apply()
    }

    private fun readStates(context: Context): JSONObject = try {
        JSONObject(prefs(context).getString("report_states", "{}").orEmpty().ifBlank { "{}" })
    } catch (_: Exception) {
        JSONObject()
    }

    private fun prune(states: JSONObject, now: Long) {
        val old = states.keys().asSequence().filter { now - (states.optJSONObject(it)?.optLong("t", 0L) ?: 0L) > ReportLogic.STATE_RETENTION_SECONDS }.toList()
        old.forEach { states.remove(it) }
    }
}

/** Sends the queued reminder results to the website. */
object ReportSender {
    private val lock = Any()

    fun flushAsync(context: Context) {
        val app = context.applicationContext
        Thread { flush(app) }.start()
    }

    /** Blocking. Returns a one-line outcome. Safe to call from anywhere in the background; calls run one at a time. */
    fun flush(context: Context): String = synchronized(lock) {
        val app = context.applicationContext
        if (!StatusStore.enabled(app)) return "Status reporting is off"
        val url = ReminderStore.load(app).serverUrl
        if (url.isBlank()) return "No server address set"
        var delivered = 0
        repeat(10) { // at most 500 events per call
            val batch = ReportTracker.queue(app).take(ReportLogic.BATCH)
            if (batch.isEmpty()) return finish(app, if (delivered == 0) "Nothing waiting to report" else "Reported $delivered result(s) to the website")
            val body = JSONObject().put("events", org.json.JSONArray().also { a -> batch.forEach { a.put(ReportCodec.eventToJson(it)) } })
            val r = GatewayClient.post(app, url, "reminder_status", body)
            when {
                r.status == 200 -> {
                    val answered = mutableSetOf<Int>()
                    val results = r.json?.optJSONArray("results")
                    if (results != null) {
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            val reason = item.optString("reason")
                            if (item.optString("result") == "rejected" && reason != "unknown_appointment") {
                                GatewayLog.append(app, "Website refused a reminder report: $reason")
                            }
                            answered.add(item.optInt("index", -1))
                        }
                    }
                    if (answered.isEmpty()) return finish(app, "Website answered without results; will retry")
                    ReportTracker.removeAnswered(app, batch, answered)
                    delivered += answered.size
                }
                r.status == 403 -> return finish(app, "Website does not allow status reports for this phone (Settings > SMS gateway > Allow status reports)")
                r.status == 401 -> return finish(app, "Website refused this phone's key (401)")
                r.status == 0 -> return finish(app, "Could not reach the website: ${r.error}; ${ReportTracker.pendingCount(app)} waiting")
                else -> return finish(app, "Website answered HTTP ${r.status}; ${ReportTracker.pendingCount(app)} waiting")
            }
        }
        finish(app, "Reported $delivered result(s) to the website; more are waiting")
    }

    private fun finish(app: Context, text: String): String {
        StatusStore.setReportText(app, text)
        return text
    }
}

/** What the phone tells the website about itself every few minutes (Status reports setting). Contains no customer data. */
object Heartbeat {
    fun payload(context: Context): JSONObject {
        val app = context.applicationContext
        val settings = ReminderStore.load(app)
        val info = try { app.packageManager.getPackageInfo(app.packageName, 0) } catch (_: Exception) { null }
        val code = if (info == null) 0 else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
        val lastRun = ReminderStore.lastRunAt(app)
        val o = JSONObject()
            .put("app_version", info?.versionName ?: "unknown")
            .put("version_code", code)
            .put("android_sdk", Build.VERSION.SDK_INT)
            .put("sms_permission", app.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED)
            .put("exact_alarms", Reliability.exactAlarmsAllowed(app))
            .put("battery_unrestricted", Reliability.batteryUnrestricted(app))
            .put("notifications", Reliability.notificationsEnabled(app))
            .put("in_doze", Reliability.deviceIdle(app))
            .put("standby_bucket", Reliability.standbyBucketName(app))
            .put("sim_count", SimHelper.activeSims(app).size)
            .put("reminders_enabled", settings.enabled)
            .put("dry_run", settings.dryRun)
            .put("pilot_active", settings.pilotMobile.isNotBlank())
            .put("pending_reports", ReportTracker.pendingCount(app))
            .put("clock_offset_s", app.getSharedPreferences("gateway", Context.MODE_PRIVATE).getLong("api_clock_offset", 0L))
            .put("heartbeat_minutes", StatusStore.intervalMinutes(app))
            .put("summary_enabled", SummaryStore.load(app).enabled)
            .put("upload_logs", StatusStore.uploadLogs(app))
        if (lastRun > 0) {
            o.put("last_run_at", lastRun / 1000)
            o.put("last_run", ReminderStore.lastRun(app).take(200))
        }
        SummaryStore.lastRun(app).takeIf { it.isNotBlank() }?.let { o.put("last_summary", it.take(200)) }
        if (settings.enabled) o.put("next_reminder_at", ReminderScheduler.nextOccurrence(settings.minuteOfDay, System.currentTimeMillis()) / 1000)
        return o
    }

    /** Blocking. Sends the heartbeat, then any waiting reports. Returns a one-line outcome. */
    fun send(context: Context): String {
        val app = context.applicationContext
        if (!StatusStore.enabled(app)) return "Status reporting is off"
        val url = ReminderStore.load(app).serverUrl
        if (url.isBlank()) return "No server address set"
        if (!keyExists()) return "This phone has no key yet"
        val r = GatewayClient.post(app, url, "heartbeat", payload(app))
        val (ok, text) = when {
            r.status == 200 -> true to "OK at ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())}"
            r.status == 403 -> false to "Website does not allow status reports for this phone (Settings > SMS gateway > Allow status reports)"
            r.status == 401 -> false to "Website refused this phone's key (401)"
            r.status == 0 -> false to "Could not reach the website: ${r.error}"
            else -> false to "Website answered HTTP ${r.status}"
        }
        val changed = StatusStore.setHeartbeat(app, ok, if (ok) "OK" else text)
        if (!ok && changed) GatewayLog.append(app, "Heartbeat failed: $text")
        if (ok && changed) GatewayLog.append(app, "Heartbeat reaching the website again")
        if (ok && ReportTracker.pendingCount(app) > 0) ReportSender.flush(app) // a good moment to clear the backlog
        if (ok) {
            // The reply is also how the website asks for a job. Do it, then send the log so it includes what just happened.
            try { CommandRunner.handle(app, CommandLogic.parse(r.json)) } catch (e: Exception) { GatewayLog.append(app, "Website request crashed: ${e.javaClass.simpleName}") }
            try {
                val up = LogUploader.upload(app)
                if (up != null) {
                    if (up.startsWith("Log upload failed") && StatusStore.lastLogUploadText(app) != up) GatewayLog.append(app, up)
                    StatusStore.setLogUploadText(app, up)
                }
            } catch (_: Exception) {}
        }
        return text
    }
}

private fun keyExists(): Boolean = try { GatewayKeys.exists() } catch (_: Exception) { false }

object HeartbeatScheduler {
    const val ACTION = "au.com.boomy.smsgateway.HEARTBEAT"
    private const val CODE = 7101
    /** The configured gap between heartbeats. */
    fun intervalMs(context: Context): Long = StatusStore.intervalMinutes(context) * 60_000L

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, CODE,
        Intent(context, HeartbeatAlarmReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun configured(context: Context) =
        StatusStore.enabled(context) && ReminderStore.load(context).serverUrl.isNotBlank() && keyExists()

    /** Schedules the next heartbeat, or cancels the chain when reporting is off or not set up. */
    fun arm(context: Context, inMs: Long? = null) {
        val app = context.applicationContext
        if (configured(app)) {
            Scheduler.setAlarm(app, System.currentTimeMillis() + (inMs ?: intervalMs(app)), pending(app))
        } else {
            app.getSystemService(AlarmManager::class.java)?.cancel(pending(app))
        }
    }

    /** Sends one now in the background if the last one is older than [olderThanMs]. */
    fun sendIfStale(context: Context, olderThanMs: Long? = null) {
        val app = context.applicationContext
        if (!configured(app)) return
        if (System.currentTimeMillis() - StatusStore.lastHeartbeatAt(app) < (olderThanMs ?: intervalMs(app))) return
        Thread { Heartbeat.send(app) }.start()
    }
}

class HeartbeatAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        HeartbeatScheduler.arm(app) // next one first, so a crash below cannot end the chain
        val pending = goAsync()
        Thread {
            try {
                Heartbeat.send(app)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

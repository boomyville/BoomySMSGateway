package au.com.boomy.smsgateway

import android.content.Context
import org.json.JSONObject

/** Everything the appointment-reminder feature lets the user change. */
data class ReminderSettings(
    /** Site address, e.g. https://example.com (or the full address of gateway_api.php). */
    val serverUrl: String = "",
    val enabled: Boolean = false,
    val minuteOfDay: Int = 9 * 60 + 30,
    /** 0 = remind about today's appointments, 1 = tomorrow's. */
    val dayOffset: Int = 1,
    val template: String = ReminderRules.DEFAULT_TEMPLATE,
    val sim: SimChoice = SimChoice.DEFAULT,
    /** Testing: when set, only this customer is ever fetched and texted. */
    val pilotMobile: String = "",
    /** Log what would be sent instead of sending. On by default so nothing reaches customers by surprise. */
    val dryRun: Boolean = true
)

object ReminderStore {
    private const val RETENTION_MS = 60L * 24 * 60 * 60 * 1000
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun load(context: Context): ReminderSettings {
        val p = prefs(context)
        val d = ReminderSettings()
        return ReminderSettings(
            serverUrl = p.getString("rem_url", d.serverUrl).orEmpty(),
            enabled = p.getBoolean("rem_enabled", d.enabled),
            minuteOfDay = p.getInt("rem_minute", d.minuteOfDay).coerceIn(0, 24 * 60 - 1),
            dayOffset = p.getInt("rem_offset", d.dayOffset).coerceIn(0, 1),
            template = p.getString("rem_template", d.template)?.ifBlank { d.template } ?: d.template,
            sim = SimChoice.fromName(p.getString("rem_sim", d.sim.name)),
            pilotMobile = p.getString("rem_pilot", d.pilotMobile).orEmpty(),
            dryRun = p.getBoolean("rem_dry", d.dryRun)
        )
    }

    fun save(context: Context, s: ReminderSettings) {
        prefs(context).edit()
            .putString("rem_url", s.serverUrl)
            .putBoolean("rem_enabled", s.enabled)
            .putInt("rem_minute", s.minuteOfDay)
            .putInt("rem_offset", s.dayOffset)
            .putString("rem_template", s.template)
            .putString("rem_sim", s.sim.name)
            .putString("rem_pilot", s.pilotMobile)
            .putBoolean("rem_dry", s.dryRun)
            .apply()
    }

    // ── "already reminded" ledger, so a retry or a second run never texts the same appointment twice ──

    fun sentKeys(context: Context): Set<String> = synchronized(lock) { readLedger(context).keys().asSequence().toSet() }

    fun markSent(context: Context, key: String) = synchronized(lock) {
        val ledger = readLedger(context)
        val now = System.currentTimeMillis()
        ledger.put(key, now)
        val old = ledger.keys().asSequence().filter { now - ledger.optLong(it) > RETENTION_MS }.toList()
        old.forEach { ledger.remove(it) }
        prefs(context).edit().putString("rem_ledger", ledger.toString()).apply()
    }

    /** Forget that a reminder went out, because Android reported the send failed, so the next run tries it again. */
    fun unmarkSent(context: Context, key: String) = synchronized(lock) {
        val ledger = readLedger(context)
        if (ledger.has(key)) {
            ledger.remove(key)
            prefs(context).edit().putString("rem_ledger", ledger.toString()).apply()
        }
    }

    fun clearLedger(context: Context) = synchronized(lock) {
        prefs(context).edit().remove("rem_ledger").apply()
    }

    private fun readLedger(context: Context): JSONObject = try {
        JSONObject(prefs(context).getString("rem_ledger", "{}").orEmpty().ifBlank { "{}" })
    } catch (_: Exception) {
        JSONObject()
    }

    // ── run state ──

    /** The day (yyyy-MM-dd) a held or failed run is still waiting to remind about. */
    fun retryTarget(context: Context): String = prefs(context).getString("rem_retry_target", "").orEmpty()

    fun setRetryTarget(context: Context, value: String) {
        prefs(context).edit().putString("rem_retry_target", value).apply()
    }

    fun retryAttempts(context: Context): Int = prefs(context).getInt("rem_retry_attempts", 0)

    fun setRetryAttempts(context: Context, value: Int) {
        prefs(context).edit().putInt("rem_retry_attempts", value).apply()
    }

    /** One line describing the last run, shown on the settings screen. */
    fun lastRun(context: Context): String = prefs(context).getString("rem_last_run", "").orEmpty()

    fun setLastRun(context: Context, value: String) {
        prefs(context).edit().putString("rem_last_run", value).putLong("rem_last_run_at", System.currentTimeMillis()).apply()
    }

    /** When the last run finished (epoch milliseconds), or 0. */
    fun lastRunAt(context: Context): Long = prefs(context).getLong("rem_last_run_at", 0L)
}

package au.com.boomy.smsgateway

import android.content.Context

/** Persists [SendWindowSettings] in the same private preferences file as everything else. */
object SendWindowStore {
    private const val ENABLED = "sw_enabled"
    private const val START = "sw_start_minute"
    private const val END = "sw_end_minute"
    private const val DAYS = "sw_days"
    private const val BEHAVIOUR = "sw_behaviour"

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun load(context: Context): SendWindowSettings {
        val defaults = SendWindowSettings()
        val p = prefs(context)
        // A missing key means "never changed" (all days); an empty string means the user unticked every day.
        val days = if (p.contains(DAYS)) {
            p.getString(DAYS, "").orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }.toSet()
        } else {
            defaults.days
        }
        return SendWindowSettings(
            enabled = p.getBoolean(ENABLED, defaults.enabled),
            startMinute = p.getInt(START, defaults.startMinute).coerceIn(0, 1439),
            endMinute = p.getInt(END, defaults.endMinute).coerceIn(0, 1439),
            days = days,
            behaviour = BlockedBehaviour.fromName(p.getString(BEHAVIOUR, null))
        )
    }

    fun save(context: Context, settings: SendWindowSettings) {
        prefs(context).edit()
            .putBoolean(ENABLED, settings.enabled)
            .putInt(START, settings.startMinute)
            .putInt(END, settings.endMinute)
            .putString(DAYS, settings.days.sorted().joinToString(","))
            .putString(BEHAVIOUR, settings.behaviour.name)
            .apply()
    }
}

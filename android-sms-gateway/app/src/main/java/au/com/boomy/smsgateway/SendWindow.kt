package au.com.boomy.smsgateway

import java.util.Calendar

/** What to do with an automated message that comes due outside the allowed sending times. */
enum class BlockedBehaviour(val label: String) {
    ABORT("Abort the send"),
    RETRY("Retry at the next allowed time");

    companion object {
        fun fromName(name: String?): BlockedBehaviour = entries.firstOrNull { it.name == name } ?: ABORT
    }
}

/**
 * "Safe sending times". Defaults to business hours (09:00 to 17:00) on every day. Days use
 * [Calendar.DAY_OF_WEEK] numbering (Sunday = 1 ... Saturday = 7). Minutes are minutes after midnight.
 */
data class SendWindowSettings(
    val enabled: Boolean = true,
    val startMinute: Int = 9 * 60,
    val endMinute: Int = 17 * 60,
    val days: Set<Int> = (Calendar.SUNDAY..Calendar.SATURDAY).toSet(),
    val behaviour: BlockedBehaviour = BlockedBehaviour.ABORT
)

/**
 * Pure rules with no Android dependencies, evaluated in the phone's current time zone.
 *
 * The window is [start, end): the end minute itself is outside. If start is after end the window
 * runs overnight (e.g. 20:00 to 06:00). If start equals end every hour is allowed. The weekday that
 * is checked is always the weekday of the moment being tested, so for an overnight window the early
 * morning hours belong to the day they fall on.
 */
object SendWindow {
    private const val SEARCH_DAYS = 14

    fun isAllowed(settings: SendWindowSettings, millis: Long): Boolean {
        if (!settings.enabled) return true
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        if (cal.get(Calendar.DAY_OF_WEEK) !in settings.days) return false
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val start = settings.startMinute
        val end = settings.endMinute
        return when {
            start == end -> true
            start < end -> minute in start until end
            else -> minute >= start || minute < end
        }
    }

    /** [from] if sending is allowed then, otherwise the first allowed minute after it; null if none within two weeks. */
    fun nextAllowed(settings: SendWindowSettings, from: Long): Long? {
        if (isAllowed(settings, from)) return from
        val cal = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 1)
        }
        repeat(SEARCH_DAYS * 24 * 60) {
            if (isAllowed(settings, cal.timeInMillis)) return cal.timeInMillis
            cal.add(Calendar.MINUTE, 1)
        }
        return null
    }
}

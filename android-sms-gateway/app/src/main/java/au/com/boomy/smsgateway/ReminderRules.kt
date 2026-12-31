package au.com.boomy.smsgateway

import java.time.OffsetDateTime

/** One appointment as the website's API returns it. Only what a reminder needs. */
data class ApiAppointment(
    val id: Long,
    val start: String,      // ISO 8601 with the practice's UTC offset, e.g. 2027-01-05T09:30:00+11:00
    val status: String,
    val type: String,
    val provider: String,
    val customerName: String,
    val mobile: String
)

enum class SkipReason(val label: String) {
    ALREADY_SENT("already reminded"),
    NOT_PILOT("not the pilot mobile"),
    BAD_STATUS("status is not bookable"),
    NO_NUMBER("no usable mobile number"),
    STARTED("already started")
}

data class ReminderDecision(val appointment: ApiAppointment, val skip: SkipReason?) {
    val send: Boolean get() = skip == null
}

/** Pure rules (no Android dependencies) for deciding who gets a reminder and what it says. */
object ReminderRules {
    const val DEFAULT_TEMPLATE =
        "Hi {name}, a reminder of your {type} appointment with {provider} on {date} at {time}. Please call us if you need to change it."

    /** The statuses worth reminding. The website's default feed uses the same three. */
    val REMINDABLE_STATUSES = setOf("booked", "unconfirmed", "confirmed")

    private const val MATCH_DIGITS = 9

    fun firstName(fullName: String): String = fullName.trim().split(Regex("\\s+")).firstOrNull().orEmpty()

    private fun digits(value: String): String = value.filter { it in '0'..'9' }

    /** Last 9 digits, so 0412 345 678 and +61 412 345 678 compare equal. Null when there are too few digits. */
    fun matchKey(mobile: String): String? {
        val d = digits(mobile)
        return if (d.length < MATCH_DIGITS || d.length > 15) null else d.takeLast(MATCH_DIGITS)
    }

    fun sameMobile(a: String, b: String): Boolean {
        val keyA = matchKey(a) ?: return false
        return keyA == matchKey(b)
    }

    /** What to hand to SmsManager: digits with an optional leading +, or null if it is not a plausible number. */
    fun smsNumber(raw: String): String? {
        val trimmed = raw.trim()
        val d = digits(trimmed)
        if (d.length < 8 || d.length > 15) return null
        return if (trimmed.startsWith("+")) "+$d" else d
    }

    fun ledgerKey(a: ApiAppointment): String = "${a.id}|${a.start}"

    private fun parse(start: String): OffsetDateTime? = try {
        OffsetDateTime.parse(start)
    } catch (_: Exception) {
        null
    }

    private val DAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
    private val MONTHS = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December"
    )

    /** "Tuesday 5 January", in the practice's own time zone (the offset the server sent). */
    fun dateText(start: String): String {
        val t = parse(start) ?: return start
        return "${DAYS[t.dayOfWeek.value - 1]} ${t.dayOfMonth} ${MONTHS[t.monthValue - 1]}"
    }

    /** "9:30am" */
    fun timeText(start: String): String {
        val t = parse(start) ?: return start
        val hour12 = if (t.hour % 12 == 0) 12 else t.hour % 12
        return "%d:%02d%s".format(hour12, t.minute, if (t.hour < 12) "am" else "pm")
    }

    /** Tokens: {name} (first name), {fullname}, {date}, {time}, {type}, {provider}. */
    fun render(template: String, a: ApiAppointment): String {
        val values = mapOf(
            "name" to firstName(a.customerName),
            "fullname" to a.customerName.trim(),
            "date" to dateText(a.start),
            "time" to timeText(a.start),
            "type" to a.type,
            "provider" to a.provider
        )
        return Regex("\\{(\\w+)\\}").replace(template) { m ->
            values[m.groupValues[1].lowercase()] ?: m.value
        }
    }

    /**
     * Decides what to do with each appointment the API returned.
     *
     * [pilotMobile] is the "only this customer" testing filter. The server is asked to filter, but an older
     * server would silently ignore the parameter and return everybody, so the phone checks it again: with a
     * pilot number set, nobody else can ever be texted.
     */
    fun plan(
        appointments: List<ApiAppointment>,
        pilotMobile: String?,
        alreadySent: Set<String>,
        nowMillis: Long
    ): List<ReminderDecision> = appointments.map { a ->
        val skip = when {
            a.status.lowercase() !in REMINDABLE_STATUSES -> SkipReason.BAD_STATUS
            !pilotMobile.isNullOrBlank() && !sameMobile(a.mobile, pilotMobile) -> SkipReason.NOT_PILOT
            smsNumber(a.mobile) == null -> SkipReason.NO_NUMBER
            ledgerKey(a) in alreadySent -> SkipReason.ALREADY_SENT
            (parse(a.start)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE) < nowMillis -> SkipReason.STARTED
            else -> null
        }
        ReminderDecision(a, skip)
    }
}

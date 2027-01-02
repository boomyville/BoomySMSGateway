package au.com.boomy.smsgateway

/** One result to tell the website about: a reminder that was sent, delivered, or failed. */
data class ReportEvent(
    val appointmentId: Long,
    /** The appointment's start exactly as the API gave it (ISO 8601 with offset). */
    val start: String,
    /** "sent", "delivered" or "failed". */
    val status: String,
    /** A fixed failure code (see [ReportLogic.sendFailureCode]); only for "failed". */
    val detail: String?,
    /** When it happened, epoch seconds on this phone's (offset-corrected) clock. */
    val at: Long
)

/** Identifies the reminder a text belongs to. Never contains a name, number or message. */
data class ReportKey(val appointmentId: Long, val start: String) {
    val text: String get() = "$appointmentId|$start"

    companion object {
        fun parse(text: String?): ReportKey? {
            val i = text?.indexOf('|') ?: return null
            if (i < 1) return null
            val id = text.substring(0, i).toLongOrNull() ?: return null
            val start = text.substring(i + 1)
            return if (start.isBlank()) null else ReportKey(id, start)
        }
    }
}

enum class DeliveryVerdict { DELIVERED, PENDING, FAILED }

/** Where one text (possibly several segments) has got to. Segments are counted by index so repeats are harmless. */
data class MessageState(
    val parts: Int,
    val sentParts: Set<Int> = emptySet(),
    val deliveredParts: Set<Int> = emptySet(),
    val sentReported: Boolean = false,
    val deliveredReported: Boolean = false,
    val failedReported: Boolean = false
)

/** The next state and, when something worth telling the website happened, what to tell it. */
data class Transition(val state: MessageState, val status: String?, val detail: String?)

/** Pure rules for turning Android's callbacks into website reports. No Android classes, so they can be tested anywhere. */
object ReportLogic {
    const val MAX_QUEUE = 500
    const val BATCH = 50
    const val STATE_RETENTION_SECONDS = 7L * 24 * 3600

    // Values of SmsManager.RESULT_ERROR_*, written out so this file needs no Android classes.
    private const val ERR_GENERIC = 1
    private const val ERR_RADIO_OFF = 2
    private const val ERR_NULL_PDU = 3
    private const val ERR_NO_SERVICE = 4

    /** A short fixed code for a failed send. Fixed codes mean no customer text can leak into the report. */
    fun sendFailureCode(resultCode: Int): String = when (resultCode) {
        ERR_GENERIC -> "generic_failure"
        ERR_RADIO_OFF -> "radio_off"
        ERR_NULL_PDU -> "null_pdu"
        ERR_NO_SERVICE -> "no_service"
        else -> "other"
    }

    /**
     * Reads the TP-Status of an SMS status report (3GPP TS 23.040): 0x00-0x1F delivered, 0x20-0x3F the network is
     * still trying (more reports will follow), 0x40 and above a permanent failure.
     */
    fun deliveryVerdict(tpStatus: Int): DeliveryVerdict = when {
        tpStatus in 0x00..0x1F -> DeliveryVerdict.DELIVERED
        tpStatus in 0x20..0x3F -> DeliveryVerdict.PENDING
        tpStatus >= 0x40 -> DeliveryVerdict.FAILED
        else -> DeliveryVerdict.PENDING
    }

    fun begin(parts: Int): MessageState = MessageState(parts = parts.coerceAtLeast(1))

    /** Android says one segment was (or was not) handed to the network. */
    fun onSent(state: MessageState, part: Int, ok: Boolean, code: String): Transition {
        if (!ok) {
            if (state.failedReported) return Transition(state, null, null)
            return Transition(state.copy(failedReported = true), "failed", code)
        }
        val sent = state.sentParts + part
        var next = state.copy(sentParts = sent)
        if (sent.size >= state.parts && !state.sentReported && !state.failedReported) {
            next = next.copy(sentReported = true)
            return Transition(next, "sent", null)
        }
        return Transition(next, null, null)
    }

    /** The carrier's status report for one segment arrived. */
    fun onDelivery(state: MessageState, part: Int, verdict: DeliveryVerdict): Transition {
        when (verdict) {
            DeliveryVerdict.PENDING -> return Transition(state, null, null)
            DeliveryVerdict.FAILED -> {
                if (state.failedReported || state.deliveredReported) return Transition(state, null, null)
                return Transition(state.copy(failedReported = true), "failed", "delivery_failed")
            }
            DeliveryVerdict.DELIVERED -> {
                val delivered = state.deliveredParts + part
                var next = state.copy(deliveredParts = delivered)
                if (delivered.size >= state.parts && !state.deliveredReported && !state.failedReported) {
                    next = next.copy(deliveredReported = true)
                    return Transition(next, "delivered", null)
                }
                return Transition(next, null, null)
            }
        }
    }

    /** The send never got as far as Android (no permission, SIM missing, exception). */
    fun onSubmitFailed(state: MessageState?, code: String): Transition {
        val s = state ?: MessageState(parts = 1)
        if (s.failedReported) return Transition(s, null, null)
        return Transition(s.copy(failedReported = true), "failed", code)
    }

    /**
     * Adds [event] to [queue]. An older result for the same reminder that this one supersedes is dropped,
     * and the queue never grows past [MAX_QUEUE] (oldest first out).
     */
    fun enqueue(queue: List<ReportEvent>, event: ReportEvent): List<ReportEvent> {
        val kept = queue.filterNot { it.appointmentId == event.appointmentId && it.start == event.start && it.status == event.status }
        val all = kept + event
        return if (all.size > MAX_QUEUE) all.takeLast(MAX_QUEUE) else all
    }

    /** Removes the events the server answered for (by index into [sent]); anything it did not answer stays. */
    fun remaining(queue: List<ReportEvent>, sent: List<ReportEvent>, answeredIndexes: Set<Int>): List<ReportEvent> {
        val answered = sent.filterIndexed { i, _ -> i in answeredIndexes }.toSet()
        return queue.filterNot { it in answered }
    }
}

/** Saving and loading the above as JSON text (for SharedPreferences). Unreadable data becomes "nothing", never a crash. */
object ReportCodec {
    fun eventToJson(e: ReportEvent): org.json.JSONObject = org.json.JSONObject()
        .put("appointment_id", e.appointmentId)
        .put("start_time", e.start)
        .put("status", e.status)
        .put("at", e.at)
        .also { if (e.detail != null) it.put("detail", e.detail) }

    fun eventFromJson(o: org.json.JSONObject): ReportEvent? {
        val id = o.optLong("appointment_id", 0L)
        val start = o.optString("start_time", "")
        val status = o.optString("status", "")
        if (id < 1 || start.isBlank() || status !in setOf("sent", "delivered", "failed")) return null
        val detail = if (o.has("detail")) o.optString("detail") else null
        return ReportEvent(id, start, status, detail, o.optLong("at", 0L))
    }

    fun queueToText(queue: List<ReportEvent>): String {
        val a = org.json.JSONArray()
        queue.forEach { a.put(eventToJson(it)) }
        return a.toString()
    }

    fun queueFromText(text: String?): List<ReportEvent> = try {
        val a = org.json.JSONArray(if (text.isNullOrBlank()) "[]" else text)
        (0 until a.length()).mapNotNull { eventFromJson(a.getJSONObject(it)) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun intArray(values: Set<Int>): org.json.JSONArray {
        val a = org.json.JSONArray()
        values.sorted().forEach { a.put(it) }
        return a
    }

    fun stateToJson(s: MessageState, at: Long): org.json.JSONObject = org.json.JSONObject()
        .put("p", s.parts)
        .put("s", intArray(s.sentParts))
        .put("d", intArray(s.deliveredParts))
        .put("sr", s.sentReported).put("dr", s.deliveredReported).put("f", s.failedReported)
        .put("t", at)

    fun stateFromJson(o: org.json.JSONObject): MessageState {
        fun ints(name: String): Set<Int> {
            val a = o.optJSONArray(name) ?: return emptySet()
            return (0 until a.length()).map { a.optInt(it) }.toSet()
        }
        return MessageState(
            parts = o.optInt("p", 1).coerceAtLeast(1),
            sentParts = ints("s"), deliveredParts = ints("d"),
            sentReported = o.optBoolean("sr"), deliveredReported = o.optBoolean("dr"), failedReported = o.optBoolean("f")
        )
    }
}

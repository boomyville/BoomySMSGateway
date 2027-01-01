package au.com.boomy.smsgateway

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One expected send of the reschedule test and what actually happened to it. */
data class TestRunRecord(
    val number: Int,
    val dueAt: Long,
    /** 0 when the run never happened (for example the phone was off, so the run was skipped). */
    val firedAt: Long,
    val status: String,
    /** Later timetable slots that had already passed when this alarm finally fired, so they were skipped. */
    val skippedSlots: Int = 0,
    val deviceIdle: Boolean = false,
    val standbyBucket: String = ""
) {
    val lateMs: Long get() = if (firedAt > 0L) firedAt - dueAt else 0L
}

data class TestSummary(
    val recorded: Int,
    val onTime: Int,
    val late: Int,
    val missed: Int,
    val skippedSlots: Int,
    val worstLateMs: Long,
    val sendFailures: Int
)

/** Pure timing rules and report text for the reschedule test (no Android dependencies). */
object ScheduleTestLogic {
    const val ON_TIME_LEEWAY_MS = 120_000L
    const val MAX_RUNS = 500

    /** First slot of the timetable strictly after [now], stepping from [anchor] in [stepMs] steps. */
    fun nextAfter(anchor: Long, now: Long, stepMs: Long): Long {
        require(stepMs > 0) { "step must be positive" }
        if (anchor > now) return anchor
        return anchor + ((now - anchor) / stepMs + 1) * stepMs
    }

    /** How many timetable slots lie strictly between the slot that just fired and the next one. */
    fun skippedSlots(dueAt: Long, next: Long, stepMs: Long): Int =
        if (stepMs <= 0L || next <= dueAt) 0 else ((next - dueAt) / stepMs - 1).toInt().coerceAtLeast(0)

    fun summarize(records: List<TestRunRecord>): TestSummary {
        var onTime = 0
        var late = 0
        var missed = 0
        var skipped = 0
        var worst = 0L
        var failures = 0
        for (r in records) {
            skipped += r.skippedSlots
            if (r.firedAt == 0L) {
                missed++
                continue
            }
            if (r.lateMs > ON_TIME_LEEWAY_MS) late++ else onTime++
            if (r.lateMs > worst) worst = r.lateMs
            if (r.status.startsWith("Failed")) failures++
        }
        return TestSummary(records.size, onTime, late, missed, skipped, worst, failures)
    }

    fun duration(millis: Long): String {
        val totalSeconds = millis / 1000L
        return when {
            totalSeconds < 90 -> "${totalSeconds}s"
            totalSeconds < 3600 -> "${totalSeconds / 60}m"
            else -> "${totalSeconds / 3600}h ${(totalSeconds % 3600) / 60}m"
        }
    }

    private fun clock(millis: Long, locale: Locale) = SimpleDateFormat("EEE HH:mm", locale).format(Date(millis))

    /** Human-readable summary, newest runs first. [overdueMs] > 0 means the next alarm is overdue right now. */
    fun report(
        records: List<TestRunRecord>,
        planned: Int,
        overdueMs: Long,
        environment: String,
        locale: Locale = Locale.getDefault()
    ): String {
        val s = summarize(records)
        val lines = ArrayList<String>()
        val of = if (planned > 0) " of $planned" else ""
        lines.add("Runs recorded: ${s.recorded}$of")
        if (s.recorded > 0) {
            lines.add("On time (within ${ON_TIME_LEEWAY_MS / 60_000}m): ${s.onTime}; late: ${s.late}; skipped because the phone was off: ${s.missed}")
            if (s.worstLateMs > ON_TIME_LEEWAY_MS) lines.add("Worst delay: ${duration(s.worstLateMs)}")
            if (s.skippedSlots > 0) lines.add("Timetable slots lost to late alarms: ${s.skippedSlots}")
            if (s.sendFailures > 0) lines.add("Send failures: ${s.sendFailures}")
        }
        if (overdueMs > ON_TIME_LEEWAY_MS) lines.add("The next alarm is ${duration(overdueMs)} overdue right now: Android is holding it back")
        lines.add(environment)
        if (records.isNotEmpty()) lines.add("")
        for (r in records.sortedByDescending { it.number }.take(12)) {
            val delay = when {
                r.firedAt == 0L -> "never fired (${r.status})"
                r.lateMs <= ON_TIME_LEEWAY_MS -> "on time"
                else -> "${duration(r.lateMs)} late"
            }
            val skipped = if (r.skippedSlots > 0) ", ${r.skippedSlots} slot(s) skipped" else ""
            val state = if (r.firedAt > 0L) ", ${if (r.deviceIdle) "Doze" else "awake"}, ${r.standbyBucket.ifBlank { "bucket ?" }}" else ""
            val outcome = if (r.firedAt > 0L) " · ${r.status}" else ""
            lines.add("#${r.number} due ${clock(r.dueAt, locale)}: $delay$skipped$state$outcome")
        }
        return lines.joinToString("\n")
    }
}

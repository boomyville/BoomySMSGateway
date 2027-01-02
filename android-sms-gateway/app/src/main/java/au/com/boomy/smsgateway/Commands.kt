package au.com.boomy.smsgateway

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** A job the website has asked this phone to do. The website chooses only WHICH job, never what a message says. */
data class PhoneCommand(val id: Long, val type: String)

/** Pure rules for reading the website's commands. Unknown types are ignored, so a newer site cannot confuse an older app. */
object CommandLogic {
    const val RUN_REMINDERS = "run_reminders"
    const val RUN_SUMMARY = "run_summary"
    val KNOWN = setOf(RUN_REMINDERS, RUN_SUMMARY)
    const val MAX_PER_BEAT = 3
    private const val KEEP_HANDLED = 50

    fun parse(reply: JSONObject?): List<PhoneCommand> {
        val arr = reply?.optJSONArray("commands") ?: return emptyList()
        val out = ArrayList<PhoneCommand>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            val type = o.optString("type", "")
            if (id <= 0L || type !in KNOWN || out.any { it.id == id }) continue
            out.add(PhoneCommand(id, type))
            if (out.size >= MAX_PER_BEAT) break
        }
        return out
    }

    /** Ids the phone has already acted on, oldest first, kept short. Stored as a comma-separated string. */
    fun decodeHandled(text: String): List<Long> = text.split(',').mapNotNull { it.trim().toLongOrNull() }

    fun encodeHandled(ids: List<Long>): String = ids.takeLast(KEEP_HANDLED).joinToString(",")

    fun addHandled(text: String, id: Long): String = encodeHandled(decodeHandled(text).filter { it != id } + id)

    fun isHandled(text: String, id: Long): Boolean = id in decodeHandled(text)

    /** What the website is told when a job finishes: at most 200 characters, taken from the job's own one-line outcome. */
    /** Whether a job's one-line outcome means the work happened. "Not run", "held", "aborted" and failures are reported as failed. */
    fun succeeded(outcome: String): Boolean {
        val t = outcome.lowercase()
        return listOf("not run", "not sent", "held:", "aborted", "failed", "no valid", "no result").none { t.contains(it) }
    }

    fun resultText(outcome: String): String = outcome.replace(Regex("\\s+"), " ").trim().take(200).ifBlank { "Finished" }
}

/**
 * Prepares the phone's diagnostic log for upload. The log is already written with numbers masked, but this
 * is the safety net: dry-run message previews are dropped, long digit runs and email addresses are hidden.
 */
object LogRedactor {
    private val START = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} \\| ")
    private val NAME_AND_MASKED = Regex("\\S+ \\(\\+?\\d{1,3}\u2022\u2022\u2022\\d{3}\\)")
    // Long runs, "0412 345 678" style, and "+61 ..." style. Dates such as 2027-01-05 09:30 are left alone.
    private val NUMBERS = listOf(
        Regex("\\+?\\d{8,}"),
        Regex("\\b0\\d{3}[ -]?\\d{3}[ -]?\\d{3}\\b"),
        Regex("\\+\\d{1,3}[ -]?\\d[\\d -]{6,}\\d")
    )
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private const val MAX_LEN = 400
    const val MAX_PER_UPLOAD = 100

    /** Splits the stored log into entries. A line that does not start with a timestamp belongs to the entry above it. */
    fun entries(raw: String): List<String> {
        val out = ArrayList<String>()
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            if (START.containsMatchIn(line) || out.isEmpty()) out.add(line) else out[out.size - 1] = out.last() + " " + line.trim()
        }
        return out
    }

    /** The text to upload for an entry without its timestamp, or null when the entry must not leave the phone. */
    fun redact(entry: String): String? {
        val body = entry.replace(START, "")
        if (body.contains("WOULD text", ignoreCase = true)) return null // a dry-run preview carries the message itself
        var out = body.replace(NAME_AND_MASKED, "(masked)")
        for (n in NUMBERS) out = out.replace(n, "[number]")
        return out
            .replace(EMAIL, "[email]")
            .trim()
            .take(MAX_LEN)
            .ifBlank { null }
    }

    /** Seconds since 1970 from the entry's local timestamp, or null if it has none. */
    fun timestamp(entry: String, zone: TimeZone = TimeZone.getDefault()): Long? {
        if (entry.length < 19 || !START.containsMatchIn(entry)) return null
        return try {
            val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            f.timeZone = zone
            f.isLenient = false
            (f.parse(entry.substring(0, 19))?.time ?: return null) / 1000
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Entries not uploaded yet: everything after [marker] (the last entry already handled), or the newest
     * [MAX_PER_UPLOAD] when the marker is gone (the log is capped and old entries fall off the front).
     */
    fun pending(all: List<String>, marker: String): List<String> {
        val at = if (marker.isBlank()) -1 else all.indexOfLast { it == marker }
        val fresh = if (at >= 0) all.subList(at + 1, all.size) else all
        return fresh.takeLast(MAX_PER_UPLOAD)
    }

    /** The JSON body for one upload, plus how many entries were left out for privacy. */
    fun body(entries: List<String>, zone: TimeZone = TimeZone.getDefault()): Pair<JSONObject, Int> {
        val lines = JSONArray()
        var dropped = 0
        for (e in entries) {
            val text = redact(e)
            val at = timestamp(e, zone)
            if (text == null || at == null) { dropped++; continue }
            lines.put(JSONObject().put("at", at).put("text", text))
        }
        return JSONObject().put("lines", lines) to dropped
    }
}

/** Uploads the phone's log to the website, if allowed. */
object LogUploader {
    private val lock = Any()

    /** Blocking. Returns a short outcome, or null when there was nothing to do. */
    fun upload(context: Context): String? = synchronized(lock) {
        val app = context.applicationContext
        if (!StatusStore.uploadLogs(app)) return null
        val prefs = app.getSharedPreferences("gateway", Context.MODE_PRIVATE)
        val all = LogRedactor.entries(prefs.getString("logs", "").orEmpty())
        if (all.isEmpty()) return null
        val fresh = LogRedactor.pending(all, StatusStore.logMarker(app))
        if (fresh.isEmpty()) return null
        val url = ReminderStore.load(app).serverUrl
        var lastSent: String? = null
        var count = 0
        for (chunk in fresh.chunked(LogRedactor.MAX_PER_UPLOAD)) {
            val (body, _) = LogRedactor.body(chunk)
            if (body.getJSONArray("lines").length() > 0) {
                val r = GatewayClient.post(app, url, "phone_logs", body)
                if (r.status != 200) return "Log upload failed (${if (r.status == 0) r.error else "HTTP ${r.status}"})"
                count += body.getJSONArray("lines").length()
            }
            lastSent = chunk.last() // advance even if every entry was filtered out, so they are not looked at again
        }
        if (lastSent != null) StatusStore.setLogMarker(app, lastSent)
        return "Uploaded $count log line(s)"
    }
}

/** Carries out commands that came back in a heartbeat reply. */
object CommandRunner {
    private val lock = Any()

    /** Blocking. Returns a one-line description of what was done, or null when there was nothing to do. */
    fun handle(context: Context, commands: List<PhoneCommand>): String? {
        if (commands.isEmpty()) return null
        val app = context.applicationContext
        val url = ReminderStore.load(app).serverUrl
        var last: String? = null
        synchronized(lock) {
            for (c in commands) {
                if (CommandLogic.isHandled(StatusStore.handledCommands(app), c.id)) continue
                val claim = GatewayClient.post(app, url, "command_update", JSONObject().put("id", c.id).put("status", "claimed"))
                if (claim.status != 200 || claim.json?.optBoolean("claimed", false) != true) continue // another phone has it, or it expired
                StatusStore.setHandledCommands(app, CommandLogic.addHandled(StatusStore.handledCommands(app), c.id))
                GatewayLog.append(app, "Website asked: ${label(c.type)}")
                val (ok, text) = try {
                    val outcome = run(app, c.type)
                    CommandLogic.succeeded(outcome) to outcome
                } catch (e: Exception) {
                    false to "Crashed: ${e.javaClass.simpleName}"
                }
                val done = GatewayClient.post(
                    app, url, "command_update",
                    JSONObject().put("id", c.id).put("status", if (ok) "done" else "failed").put("result", CommandLogic.resultText(text))
                )
                GatewayLog.append(app, "Website request finished (${if (ok) "done" else "failed"}): $text" + if (done.status != 200) " [result not delivered]" else "")
                last = "${label(c.type)}: $text"
                StatusStore.setCommandText(app, "${SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(java.util.Date())} ${label(c.type)} \u2013 $text")
            }
        }
        return last
    }

    private fun label(type: String) = when (type) {
        CommandLogic.RUN_REMINDERS -> "run reminders now"
        CommandLogic.RUN_SUMMARY -> "run daily summary now"
        else -> type
    }

    /** Runs the job with the phone's own saved settings, so dry run, the template and Safe sending times still apply. */
    private fun run(app: Context, type: String): String = when (type) {
        CommandLogic.RUN_REMINDERS -> {
            val before = ReminderStore.lastRun(app)
            ReminderRunner.run(app, ReminderTrigger.REMOTE)
            ReminderStore.lastRun(app).let { if (it.isBlank() || it == before) "no result was recorded" else it }
        }
        CommandLogic.RUN_SUMMARY -> {
            val before = SummaryStore.lastRun(app)
            SummaryRunner.run(app, SummaryTrigger.REMOTE)
            SummaryStore.lastRun(app).let { if (it.isBlank() || it == before) "no result was recorded" else it }
        }
        else -> "Unknown request"
    }
}

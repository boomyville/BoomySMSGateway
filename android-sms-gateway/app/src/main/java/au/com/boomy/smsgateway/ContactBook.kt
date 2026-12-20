package au.com.boomy.smsgateway

import android.content.Context
import org.json.JSONArray

/** Read-only helpers over the on-device address book and message templates. */
object ContactBook {
    fun normalise(value: String): String =
        value.trim().replace(" ", "").replace("-", "").replace("(", "").replace(")", "")

    fun masked(value: String): String {
        val n = normalise(value)
        return if (n.length <= 4) "****" else "${n.take(3)}•••${n.takeLast(3)}"
    }

    /**
     * The nickname saved for [number], or null when there is none. A contact saved without a
     * nickname is stored under its masked number, which must never be sent to a recipient as {name}.
     */
    fun realName(context: Context, number: String): String? {
        val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
        val list = try {
            JSONArray(prefs.getString("contacts", "[]"))
        } catch (_: Exception) {
            return null
        }
        val wanted = normalise(number)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("number") != wanted) continue
            val nickname = item.optString("nickname").trim()
            return if (nickname.isBlank() || nickname == masked(wanted)) null else nickname
        }
        return null
    }
}

object MessageTemplate {
    private const val NAME_TOKEN = "{name}"

    fun usesName(template: String): Boolean = template.contains(NAME_TOKEN, ignoreCase = true)

    fun render(template: String, name: String): String =
        template.replace(NAME_TOKEN, name, ignoreCase = true)
}

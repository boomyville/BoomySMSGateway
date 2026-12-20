package au.com.boomy.smsgateway

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared on-device diagnostic log. Used by the UI, the SMS status receiver and the
 * scheduler so they all write to the same place. Phone numbers must be masked and
 * message bodies must not be passed in here.
 */
object GatewayLog {
    private const val TAG = "BoomySmsGateway"
    private val lock = Any()

    fun append(context: Context, message: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "$stamp | $message"
        Log.i(TAG, line)
        synchronized(lock) {
            val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
            val old = prefs.getString("logs", "").orEmpty()
            prefs.edit().putString("logs", (old + line + "\n").takeLast(24000)).apply()
        }
    }
}

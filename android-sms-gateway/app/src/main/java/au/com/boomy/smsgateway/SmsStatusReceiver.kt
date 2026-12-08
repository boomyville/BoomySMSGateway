package au.com.boomy.smsgateway

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.util.Log

class SmsStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = when (resultCode) {
            Activity.RESULT_OK -> "Android reported SMS submission successful"
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "SMS failed: generic failure"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "SMS failed: no cellular service"
            SmsManager.RESULT_ERROR_NULL_PDU -> "SMS failed: null PDU"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "SMS failed: radio is off"
            else -> "SMS result code: $resultCode"
        }

        Log.i("BoomySmsGateway", result)
        val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
        val old = prefs.getString("logs", "").orEmpty()
        val line = "${System.currentTimeMillis()} | $result"
        prefs.edit().putString("logs", (old + line + "\n").takeLast(24000)).apply()
    }
}

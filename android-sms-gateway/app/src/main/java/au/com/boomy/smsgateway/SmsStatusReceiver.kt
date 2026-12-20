package au.com.boomy.smsgateway

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager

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

        val tag = intent.getStringExtra(EXTRA_TAG)
        GatewayLog.append(context, if (tag.isNullOrBlank()) result else "$result [$tag]")
    }

    companion object {
        const val EXTRA_TAG = "au.com.boomy.smsgateway.EXTRA_TAG"
    }
}

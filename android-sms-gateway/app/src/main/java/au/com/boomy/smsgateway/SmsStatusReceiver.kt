package au.com.boomy.smsgateway

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.telephony.SmsMessage

class SmsStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tag = intent.getStringExtra(EXTRA_TAG)
        val key = ReportKey.parse(intent.getStringExtra(EXTRA_REPORT))
        val part = intent.getIntExtra(EXTRA_PART, 0)

        if (intent.action.orEmpty().contains("SMS_DELIVERED_")) {
            onDelivery(context, intent, tag, key, part)
            return
        }

        val ok = resultCode == Activity.RESULT_OK
        val result = when (resultCode) {
            Activity.RESULT_OK -> "Android reported SMS submission successful"
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "SMS failed: generic failure"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "SMS failed: no cellular service"
            SmsManager.RESULT_ERROR_NULL_PDU -> "SMS failed: null PDU"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "SMS failed: radio is off"
            else -> "SMS result code: $resultCode"
        }
        GatewayLog.append(context, if (tag.isNullOrBlank()) result else "$result [$tag]")

        if (key != null) {
            ReportTracker.onSent(context, key, part, ok, ReportLogic.sendFailureCode(resultCode))
            flushInBackground(context)
        }
    }

    /** The carrier's delivery receipt. Not every carrier sends one, so "delivered" may never come. */
    private fun onDelivery(context: Context, intent: Intent, tag: String?, key: ReportKey?, part: Int) {
        val verdict = try {
            val pdu = intent.getByteArrayExtra("pdu")
            val format = intent.getStringExtra("format")
            if (pdu != null) ReportLogic.deliveryVerdict(SmsMessage.createFromPdu(pdu, format).status)
            else if (resultCode == Activity.RESULT_OK) DeliveryVerdict.DELIVERED
            else DeliveryVerdict.PENDING
        } catch (_: Exception) {
            if (resultCode == Activity.RESULT_OK) DeliveryVerdict.DELIVERED else DeliveryVerdict.PENDING
        }
        val text = when (verdict) {
            DeliveryVerdict.DELIVERED -> "Carrier confirmed delivery"
            DeliveryVerdict.FAILED -> "Carrier reported the text was NOT delivered"
            DeliveryVerdict.PENDING -> "Carrier delivery report: still trying"
        }
        GatewayLog.append(context, if (tag.isNullOrBlank()) text else "$text [$tag]")
        if (key != null) {
            ReportTracker.onDelivery(context, key, part, verdict)
            flushInBackground(context)
        }
    }

    private fun BroadcastReceiver.flushInBackground(context: Context) {
        val pending = goAsync()
        Thread {
            try {
                ReportSender.flush(context.applicationContext)
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val EXTRA_TAG = "au.com.boomy.smsgateway.EXTRA_TAG"
        const val EXTRA_REPORT = "au.com.boomy.smsgateway.EXTRA_REPORT"
        const val EXTRA_PART = "au.com.boomy.smsgateway.EXTRA_PART"
    }
}

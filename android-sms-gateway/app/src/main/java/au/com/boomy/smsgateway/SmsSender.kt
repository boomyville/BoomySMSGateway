package au.com.boomy.smsgateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import java.util.concurrent.atomic.AtomicInteger

enum class SimChoice(val label: String) {
    SIM1("SIM 1"),
    SIM2("SIM 2"),
    LAST_USED("Last used SIM"),
    DEFAULT("Default SIM");

    companion object {
        fun fromName(name: String?): SimChoice = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

data class SimInfo(val slotIndex: Int, val subscriptionId: Int, val label: String)

/** The SIM a message will actually leave from. A null [subscriptionId] means "system default". */
data class SimTarget(val subscriptionId: Int?, val label: String)

object SimHelper {
    private const val PREF_LAST_SUBSCRIPTION = "last_sim_subscription_id"

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun hasPhoneStatePermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** Active SIMs ordered by slot. Empty when the Phone permission has not been granted. */
    @SuppressLint("MissingPermission")
    fun activeSims(context: Context): List<SimInfo> {
        if (!hasPhoneStatePermission(context)) return emptyList()
        return try {
            val manager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
            manager.activeSubscriptionInfoList.orEmpty()
                .filter { it.simSlotIndex >= 0 }
                .sortedBy { it.simSlotIndex }
                .map { info ->
                    val slot = "SIM ${info.simSlotIndex + 1}"
                    val carrier = info.carrierName?.toString()?.trim().orEmpty()
                    SimInfo(info.simSlotIndex, info.subscriptionId, if (carrier.isBlank()) slot else "$slot ($carrier)")
                }
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    fun isDualSim(context: Context): Boolean = activeSims(context).size >= 2

    /**
     * Turns a user's choice into a concrete SIM. SIM 1 / SIM 2 never fall back to the other SIM:
     * if the chosen SIM is unavailable this throws, so a message is never sent from the wrong number.
     */
    fun resolve(context: Context, choice: SimChoice): SimTarget {
        val sims = activeSims(context)
        return when (choice) {
            SimChoice.SIM1, SimChoice.SIM2 -> {
                val slot = if (choice == SimChoice.SIM1) 0 else 1
                val sim = sims.firstOrNull { it.slotIndex == slot }
                    ?: throw IllegalStateException(
                        if (!hasPhoneStatePermission(context)) "Phone permission is needed to send from ${choice.label}"
                        else "${choice.label} is not active on this phone"
                    )
                SimTarget(sim.subscriptionId, sim.label)
            }
            SimChoice.LAST_USED -> {
                val lastId = prefs(context).getInt(PREF_LAST_SUBSCRIPTION, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                val sim = sims.firstOrNull { it.subscriptionId == lastId }
                if (sim != null) SimTarget(sim.subscriptionId, sim.label) else defaultTarget(sims)
            }
            SimChoice.DEFAULT -> defaultTarget(sims)
        }
    }

    private fun defaultTarget(sims: List<SimInfo>): SimTarget {
        val id = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (id == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return SimTarget(null, "Default SIM")
        val sim = sims.firstOrNull { it.subscriptionId == id }
        return SimTarget(id, if (sim != null) "${sim.label} [default]" else "Default SIM")
    }

    fun recordUsed(context: Context, subscriptionId: Int?) {
        if (subscriptionId == null || subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return
        prefs(context).edit().putInt(PREF_LAST_SUBSCRIPTION, subscriptionId).apply()
    }
}

enum class SendMode {
    /** Split into segments only when the text needs it. Used by the scheduler. */
    AUTO,

    /** Original "direct SMS" diagnostic: one sendTextMessage call. */
    SINGLE_PART,

    /** Original "multipart" diagnostic: always sendMultipartTextMessage. */
    MULTIPART
}

data class SendResult(val ok: Boolean, val segments: Int, val simLabel: String, val error: String?)

/**
 * Sends SMS through SmsManager on a chosen SIM. Has no UI dependencies so it can be called from the
 * activity, the scheduler, and later from a server-triggered service.
 */
object SmsSender {
    private val requestCodes = AtomicInteger((System.currentTimeMillis() % 100_000L).toInt())

    fun send(
        context: Context,
        number: String,
        body: String,
        sim: SimChoice,
        mode: SendMode = SendMode.AUTO,
        tag: String? = null
    ): SendResult {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return SendResult(false, 0, sim.label, "SEND_SMS permission is not granted")
        }
        val target = try {
            SimHelper.resolve(app, sim)
        } catch (e: IllegalStateException) {
            return SendResult(false, 0, sim.label, e.message ?: "SIM unavailable")
        }

        return try {
            val manager = smsManager(app, target.subscriptionId)
            val parts: ArrayList<String> = if (mode == SendMode.SINGLE_PART) arrayListOf(body) else manager.divideMessage(body)
            val multipart = mode == SendMode.MULTIPART || parts.size > 1
            val callbackTag = if (tag == null) target.label else "${target.label}, $tag"
            val callbacks = ArrayList<PendingIntent>()
            parts.forEachIndexed { index, _ ->
                val intent = Intent(app, SmsStatusReceiver::class.java)
                    .setAction("au.com.boomy.smsgateway.SMS_SENT_$index")
                    .putExtra(SmsStatusReceiver.EXTRA_TAG, callbackTag)
                callbacks.add(
                    PendingIntent.getBroadcast(
                        app,
                        requestCodes.getAndIncrement(),
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            if (multipart) {
                manager.sendMultipartTextMessage(number, null, parts, callbacks, null)
            } else {
                manager.sendTextMessage(number, null, body, callbacks.first(), null)
            }
            SimHelper.recordUsed(app, target.subscriptionId)
            SendResult(true, parts.size, target.label, null)
        } catch (e: SecurityException) {
            SendResult(false, 0, target.label, "Android blocked SMS sending: ${e.message}")
        } catch (e: Exception) {
            SendResult(false, 0, target.label, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun smsManager(context: Context, subscriptionId: Int?): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (subscriptionId == null) base else base.createForSubscriptionId(subscriptionId)
        } else {
            if (subscriptionId == null) SmsManager.getDefault() else SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
        }
    }
}

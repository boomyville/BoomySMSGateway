package au.com.boomy.smsgateway

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telephony.SmsManager
import android.util.Log
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("gateway", MODE_PRIVATE) }
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var numberInput: EditText
    private lateinit var nicknameInput: EditText
    private lateinit var contactSpinner: Spinner
    private lateinit var templateSpinner: Spinner
    private lateinit var messageInput: EditText
    private lateinit var logView: TextView

    private val templates = listOf(
        "Choose a template…",
        "Boomy test: this is a test SMS. No action is required.",
        "Appointment reminder: this is a test reminder for your upcoming appointment.",
        "Custom message"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        refreshContacts()
        appendLog("App started; Android ${android.os.Build.VERSION.RELEASE}; device ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
    }

    override fun onResume() {
        super.onResume()
        if (::logView.isInitialized) refreshLogs()
    }

    private fun buildScreen() {
        val scroll = ScrollView(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        scroll.addView(page)
        setContentView(scroll)

        page.addView(text("Boomy SMS Gateway", 24f, true))
        page.addView(text("Diagnostic build 0.1.0 · Manual testing only", 13f))
        page.addView(text("Recipient", 17f, true))
        numberInput = edit("Mobile number, e.g. +61412345678")
        page.addView(numberInput)
        nicknameInput = edit("Nickname (optional)")
        page.addView(nicknameInput)
        page.addView(button("Save number to address book") { saveContact() })
        page.addView(text("Saved contacts", 17f, true))
        contactSpinner = Spinner(this)
        page.addView(contactSpinner)
        page.addView(button("Use selected contact") { useSelectedContact() })

        page.addView(text("Message", 17f, true))
        templateSpinner = Spinner(this)
        templateSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, templates)
        page.addView(templateSpinner)
        messageInput = edit("Enter a test message")
        messageInput.minLines = 3
        messageInput.gravity = android.view.Gravity.TOP
        page.addView(messageInput)
        templateSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position > 0 && position < templates.size - 1) messageInput.setText(templates[position])
            }
        })

        page.addView(button("Send direct SMS (SmsManager)") { sendDirect(multipart = false) })
        page.addView(button("Send multipart SMS (long message)") { sendDirect(multipart = true) })
        page.addView(button("Open SMS app (you press Send)") { openSmsApp() })

        page.addView(text("Internet diagnostics", 17f, true))
        page.addView(button("Test HTTPS access to Google") { testInternet() })
        page.addView(button("Copy curl command") {
            copyText("curl -i --max-time 15 https://www.google.com/generate_204")
            appendLog("Copied curl equivalent for Google HTTPS connectivity test")
        })
        page.addView(text("Diagnostics log", 17f, true))
        logView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xFFEFEFEF.toInt())
        }
        page.addView(logView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
        page.addView(button("Copy log") { copyText(prefs.getString("logs", "").orEmpty()) })
        page.addView(button("Clear log") {
            prefs.edit().putString("logs", "").apply()
            refreshLogs()
            appendLog("Log cleared")
        })
        page.addView(text(
            "Direct SMS requires Android's SEND_SMS permission and a working SIM. A successful submission callback is not proof of delivery. The Open SMS app option is the manual fallback.",
            12f
        ))
    }

    private fun text(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(6))
    }

    private fun edit(hintText: String) = EditText(this).apply {
        hint = hintText
        textSize = 16f
        setSingleLine(false)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
        isAllCaps = false
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun normaliseNumber(value: String): String = value.trim().replace(" ", "").replace("-", "").replace("(", "").replace(")", "")

    private fun masked(value: String): String {
        val n = normaliseNumber(value)
        return if (n.length <= 4) "****" else "${n.take(3)}•••${n.takeLast(3)}"
    }

    private fun saveContact() {
        val number = normaliseNumber(numberInput.text.toString())
        val nickname = nicknameInput.text.toString().trim()
        if (number.length < 6) {
            toast("Enter a valid mobile number first")
            return
        }
        val list = readContacts()
        val item = JSONObject().put("number", number).put("nickname", nickname.ifBlank { masked(number) })
        var replaced = false
        for (i in 0 until list.length()) {
            if (list.optJSONObject(i)?.optString("number") == number) {
                list.put(i, item)
                replaced = true
                break
            }
        }
        if (!replaced) list.put(item)
        prefs.edit().putString("contacts", list.toString()).apply()
        refreshContacts()
        appendLog("Saved local contact ${nickname.ifBlank { "(no nickname)" }} (${masked(number)})")
        toast("Contact saved on this phone")
    }

    private fun readContacts(): JSONArray = try {
        JSONArray(prefs.getString("contacts", "[]"))
    } catch (_: Exception) {
        JSONArray()
    }

    private fun refreshContacts() {
        if (!::contactSpinner.isInitialized) return
        val labels = mutableListOf("Choose a saved contact…")
        val contacts = readContacts()
        for (i in 0 until contacts.length()) {
            val item = contacts.optJSONObject(i) ?: continue
            labels.add("${item.optString("nickname")} — ${masked(item.optString("number"))}")
        }
        contactSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun useSelectedContact() {
        val index = contactSpinner.selectedItemPosition - 1
        val contacts = readContacts()
        if (index < 0 || index >= contacts.length()) {
            toast("Choose a saved contact")
            return
        }
        val item = contacts.optJSONObject(index) ?: return
        numberInput.setText(item.optString("number"))
        nicknameInput.setText(item.optString("nickname"))
    }

    private fun currentMessage(): String = messageInput.text.toString().trim()

    private fun sendDirect(multipart: Boolean) {
        val number = normaliseNumber(numberInput.text.toString())
        val body = currentMessage()
        if (number.length < 6 || body.isBlank()) {
            toast("Enter a recipient number and message")
            return
        }
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            appendLog("SEND_SMS permission missing; requesting Android runtime permission")
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQUEST_SMS)
            return
        }

        try {
            @Suppress("DEPRECATION")
            val manager = SmsManager.getDefault()
            val parts = if (multipart) manager.divideMessage(body) else arrayListOf(body)
            val callbacks = ArrayList<PendingIntent>()
            parts.forEachIndexed { index, _ ->
                val intent = Intent(this, SmsStatusReceiver::class.java).setAction("au.com.boomy.smsgateway.SMS_SENT_$index")
                callbacks.add(
                    PendingIntent.getBroadcast(
                        this,
                        (System.currentTimeMillis() % Int.MAX_VALUE).toInt() + index,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            if (parts.size > 1 || multipart) {
                manager.sendMultipartTextMessage(number, null, parts, callbacks, null)
            } else {
                manager.sendTextMessage(number, null, body, callbacks.first(), null)
            }
            appendLog("SMS request submitted via ${if (parts.size > 1 || multipart) "multipart SmsManager" else "SmsManager"} to ${masked(number)} (${parts.size} segment(s)); waiting for Android callback")
            toast("SMS request submitted; check diagnostics")
        } catch (e: SecurityException) {
            appendLog("SMS permission/security failure: ${e.javaClass.simpleName}: ${e.message}")
            toast("Android blocked SMS sending; see log")
        } catch (e: Exception) {
            appendLog("SMS send exception: ${e.javaClass.simpleName}: ${e.message}")
            toast("SMS send failed; see log")
        }
    }

    private fun openSmsApp() {
        val number = normaliseNumber(numberInput.text.toString())
        val body = currentMessage()
        if (number.length < 6 || body.isBlank()) {
            toast("Enter a recipient number and message")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).putExtra("sms_body", body)
            startActivity(intent)
            appendLog("Opened messaging app with recipient ${masked(number)} and prefilled text (message body omitted from log)")
        } catch (e: Exception) {
            appendLog("Could not open messaging app: ${e.javaClass.simpleName}: ${e.message}")
            toast("No compatible SMS app found")
        }
    }

    private fun testInternet() {
        appendLog("Starting HTTPS GET https://www.google.com/generate_204")
        executor.execute {
            val started = System.currentTimeMillis()
            var status = -1
            var detail = ""
            try {
                val connection = (URL("https://www.google.com/generate_204").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 10000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "BoomySmsGateway/0.1")
                }
                status = connection.responseCode
                detail = "response message=${connection.responseMessage}"
                connection.disconnect()
            } catch (e: Exception) {
                detail = "${e.javaClass.simpleName}: ${e.message}"
            }
            val elapsed = System.currentTimeMillis() - started
            val result = "Google HTTPS test: HTTP $status; ${elapsed}ms; $detail"
            runOnUiThread {
                appendLog(result)
                toast(if (status == 204) "Internet test passed (204)" else "Internet test finished: HTTP $status")
            }
        }
    }

    private fun appendLog(message: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "$stamp | $message"
        Log.i("BoomySmsGateway", line)
        val old = prefs.getString("logs", "").orEmpty()
        prefs.edit().putString("logs", (old + line + "\n").takeLast(24000)).apply()
        if (::logView.isInitialized) refreshLogs()
    }

    private fun refreshLogs() {
        if (::logView.isInitialized) logView.text = prefs.getString("logs", "").orEmpty().ifBlank { "No diagnostics recorded yet." }
    }

    private fun copyText(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Boomy SMS Gateway", value))
        toast("Copied to clipboard")
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_SMS) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                appendLog("Android granted SEND_SMS permission. Tap the direct SMS button again to send.")
                toast("SMS permission granted; tap Send again")
            } else {
                appendLog("Android denied SEND_SMS permission. Direct SMS is unavailable; try Open SMS app or inspect installation restrictions.")
                toast("SMS permission denied")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    companion object {
        private const val REQUEST_SMS = 4102
    }
}

package au.com.boomy.smsgateway

import android.Manifest
import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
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
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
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
    private lateinit var simStatus: TextView
    private lateinit var simPermissionButton: Button
    private lateinit var simSpinner: Spinner
    private lateinit var frequencySpinner: Spinner
    private lateinit var startButton: Button
    private lateinit var scheduleList: LinearLayout
    private var scheduleStart: Calendar = defaultStart()

    private val templates = listOf(
        "Choose a template…",
        "Boomy test: this is a test SMS. No action is required.",
        "Appointment reminder: this is a test reminder for your upcoming appointment.",
        "Hello {name}, this is a message from Boomy.",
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
        if (::simStatus.isInitialized) refreshSimSection()
        if (::scheduleList.isInitialized) refreshSchedules()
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
        page.addView(text("Diagnostic build 0.2.0 · Manual testing and scheduled messages", 13f))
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

        page.addView(text("Send from SIM", 17f, true))
        simStatus = text("", 12f)
        page.addView(simStatus)
        simPermissionButton = button("Detect SIMs (allow Phone permission)") {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE)
        }
        page.addView(simPermissionButton)
        simSpinner = Spinner(this)
        simSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, SimChoice.entries.map { it.label })
        simSpinner.setSelection(SimChoice.fromName(prefs.getString("sim_choice", null)).ordinal)
        simSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putString("sim_choice", SimChoice.entries[position].name).apply()
            }
        })
        page.addView(simSpinner)
        refreshSimSection()

        page.addView(button("Send direct SMS (SmsManager)") { sendDirect(multipart = false) })
        page.addView(button("Send multipart SMS (long message)") { sendDirect(multipart = true) })
        page.addView(button("Open SMS app (you press Send)") { openSmsApp() })

        page.addView(text("Scheduled messages", 17f, true))
        page.addView(text(
            "Uses the saved contact chosen above and the message box as the template. {name} is replaced with the contact's nickname. Each send creates a notification and a log entry.",
            12f
        ))
        frequencySpinner = Spinner(this)
        frequencySpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Frequency.entries.map { it.label })
        page.addView(frequencySpinner)
        startButton = button("") { pickStart() }
        page.addView(startButton)
        updateStartButton()
        page.addView(button("Add schedule") { addSchedule() })
        scheduleList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(scheduleList)
        refreshSchedules()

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

    private fun normaliseNumber(value: String): String = ContactBook.normalise(value)

    private fun masked(value: String): String = ContactBook.masked(value)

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

        val name = ContactBook.realName(this, number) ?: nicknameInput.text.toString().trim().ifBlank { null }
        if (MessageTemplate.usesName(body) && name == null) {
            toast("The message uses {name}; enter a nickname or choose a saved contact with one")
            return
        }
        val finalBody = MessageTemplate.render(body, name.orEmpty())

        val result = SmsSender.send(
            this,
            number,
            finalBody,
            currentSimChoice(),
            if (multipart) SendMode.MULTIPART else SendMode.SINGLE_PART
        )
        if (result.ok) {
            appendLog("SMS request submitted via ${if (multipart || result.segments > 1) "multipart SmsManager" else "SmsManager"} on ${result.simLabel} to ${masked(number)} (${result.segments} segment(s)); waiting for Android callback")
            toast("SMS request submitted; check diagnostics")
        } else {
            appendLog("SMS send failed on ${result.simLabel}: ${result.error}")
            toast("SMS send failed; see log")
        }
    }

    private fun currentSimChoice(): SimChoice =
        if (SimHelper.isDualSim(this)) SimChoice.fromName(prefs.getString("sim_choice", null)) else SimChoice.DEFAULT

    private fun refreshSimSection() {
        val granted = SimHelper.hasPhoneStatePermission(this)
        val sims = SimHelper.activeSims(this)
        simPermissionButton.visibility = if (granted) View.GONE else View.VISIBLE
        simSpinner.visibility = if (sims.size >= 2) View.VISIBLE else View.GONE
        simStatus.text = when {
            !granted -> "Allow Phone permission to detect a second SIM. Until then messages use the default SIM."
            sims.size >= 2 -> "Dual SIM detected: ${sims.joinToString(" · ") { it.label }}. Choose which SIM sends."
            sims.size == 1 -> "One active SIM detected (${sims[0].label}); it will be used."
            else -> "No active SIM detected."
        }
    }

    private fun defaultStart(): Calendar = Calendar.getInstance().apply {
        add(Calendar.MINUTE, 5)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("EEE d MMM yyyy HH:mm", Locale.getDefault()).format(Date(millis))

    private fun updateStartButton() {
        startButton.text = "First send: ${formatTime(scheduleStart.timeInMillis)} (tap to change)"
    }

    private fun pickStart() {
        val c = scheduleStart
        DatePickerDialog(this, { _, year, month, day ->
            TimePickerDialog(this, { _, hour, minute ->
                scheduleStart = Calendar.getInstance().apply {
                    set(year, month, day, hour, minute, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                updateStartButton()
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun addSchedule() {
        val index = contactSpinner.selectedItemPosition - 1
        val contacts = readContacts()
        if (index < 0 || index >= contacts.length()) {
            toast("Choose a saved contact above first")
            return
        }
        val number = contacts.optJSONObject(index)?.optString("number").orEmpty()
        val template = currentMessage()
        if (number.isBlank() || template.isBlank()) {
            toast("Choose a contact and enter a message or template")
            return
        }
        val name = ContactBook.realName(this, number)
        if (MessageTemplate.usesName(template) && name == null) {
            toast("This contact has no nickname for {name}. Save it with a nickname first")
            return
        }

        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            appendLog("Requesting permissions needed for scheduled messages (SMS, notifications)")
            requestPermissions(missing.toTypedArray(), REQUEST_SCHEDULE)
            toast("Allow the permissions, then tap Add schedule again")
            return
        }

        val frequency = Frequency.entries[frequencySpinner.selectedItemPosition]
        val now = System.currentTimeMillis()
        var first = scheduleStart.timeInMillis
        if (first <= now) {
            first = frequency.nextAfter(first, now) ?: run {
                toast("Pick a first-send time in the future")
                return
            }
        }

        val schedule = Schedule(
            id = UUID.randomUUID().toString(),
            number = number,
            nickname = name.orEmpty(),
            template = template,
            sim = currentSimChoice(),
            frequency = frequency,
            nextRun = first,
            enabled = true
        )
        ScheduleStore.upsert(this, schedule)
        Scheduler.arm(this, schedule)
        appendLog("Scheduled ${frequency.label.lowercase(Locale.getDefault())} message to ${masked(number)} on ${schedule.sim.label}; first send ${formatTime(first)}")
        if (!Scheduler.canScheduleExact(this)) {
            appendLog("Exact alarms are not allowed for this app; scheduled sends may arrive a few minutes late")
        }
        refreshSchedules()
        toast("Schedule added")
    }

    private fun refreshSchedules() {
        scheduleList.removeAllViews()
        val schedules = ScheduleStore.all(this)
        if (schedules.isEmpty()) {
            scheduleList.addView(text("No scheduled messages yet.", 12f))
            return
        }
        for (s in schedules) {
            val state = when {
                s.enabled -> "Next: ${formatTime(s.nextRun)}"
                s.frequency == Frequency.ONCE && s.lastRun > 0 -> "Finished"
                else -> "Paused"
            }
            val last = if (s.lastRun > 0) "\nLast: ${formatTime(s.lastRun)} · ${s.lastStatus}" else ""
            scheduleList.addView(text(
                "${s.nickname.ifBlank { masked(s.number) }} (${masked(s.number)}) · ${s.frequency.label} · ${s.sim.label}\n\"${s.template}\"\n$state$last",
                13f
            ))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val weight = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
            row.addView(button(if (s.enabled) "Pause" else "Resume") { toggleSchedule(s.id) }, weight())
            row.addView(button("Send now") {
                Scheduler.run(this, s.id, manual = true)
                refreshLogs()
                refreshSchedules()
            }, weight())
            row.addView(button("Delete") {
                Scheduler.cancel(this, s.id)
                ScheduleStore.remove(this, s.id)
                appendLog("Deleted schedule for ${masked(s.number)}")
                refreshSchedules()
            }, weight())
            scheduleList.addView(row)
        }
    }

    private fun toggleSchedule(id: String) {
        val current = ScheduleStore.get(this, id) ?: return
        val now = System.currentTimeMillis()
        val updated = if (current.enabled) {
            current.copy(enabled = false)
        } else {
            val next = if (current.nextRun > now) current.nextRun else current.frequency.nextAfter(current.nextRun, now)
            if (next == null) {
                toast("That time has passed. Delete it and add a new schedule")
                return
            }
            current.copy(enabled = true, nextRun = next)
        }
        ScheduleStore.upsert(this, updated)
        Scheduler.arm(this, updated)
        appendLog("${if (updated.enabled) "Resumed" else "Paused"} schedule for ${masked(updated.number)}")
        refreshSchedules()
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
        GatewayLog.append(this, message)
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
        if (requestCode == REQUEST_PHONE) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            appendLog(if (granted) "Phone permission granted; SIM detection enabled" else "Phone permission denied; messages will use the default SIM")
            refreshSimSection()
        }
        if (requestCode == REQUEST_SCHEDULE) {
            val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            appendLog(
                if (allGranted) "Scheduling permissions granted. Tap Add schedule again."
                else "Some scheduling permissions were denied. SMS permission is required to send; without notification permission sends still happen but no notification is shown."
            )
        }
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
        private const val REQUEST_PHONE = 4103
        private const val REQUEST_SCHEDULE = 4104
    }
}

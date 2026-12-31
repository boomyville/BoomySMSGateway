package au.com.boomy.smsgateway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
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
import android.widget.CheckBox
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
import java.util.TimeZone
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
    private lateinit var reliabilityStatus: TextView
    private lateinit var exactAlarmButton: Button
    private lateinit var batteryButton: Button
    private lateinit var notificationButton: Button
    private lateinit var sendWindowSummary: TextView
    private lateinit var sendWindowFrom: Button
    private lateinit var sendWindowUntil: Button
    private var sendWindow = SendWindowSettings()
    private lateinit var keyView: TextView
    private lateinit var reminderUrl: EditText
    private lateinit var reminderPilot: EditText
    private lateinit var reminderTemplate: EditText
    private lateinit var reminderSim: Spinner
    private lateinit var reminderDay: Spinner
    private lateinit var reminderTimeButton: Button
    private lateinit var reminderEnabled: CheckBox
    private lateinit var reminderDry: CheckBox
    private lateinit var reminderSummary: TextView
    private var reminderMinute = ReminderSettings().minuteOfDay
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
        if (::reliabilityStatus.isInitialized) {
            // The user may just have returned from a system settings screen.
            refreshReliability()
            Scheduler.rearmUpcoming(this)
            ReminderScheduler.arm(this) // exact alarms may just have been allowed
        }
        if (::reminderSummary.isInitialized) refreshReminderSummary()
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
        page.addView(text("Diagnostic build 0.4.0 · Manual testing, scheduled messages and appointment reminders", 13f))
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

        page.addView(text("Reliable scheduling", 17f, true))
        reliabilityStatus = text("", 12f)
        page.addView(reliabilityStatus)
        exactAlarmButton = button("Allow exact alarms (on-time sends)") {
            openSettings(Reliability.exactAlarmSettings(this), "exact alarm")
        }
        page.addView(exactAlarmButton)
        batteryButton = button("Set battery to unrestricted") {
            openSettings(Reliability.batterySettings(this), "battery")
        }
        page.addView(batteryButton)
        notificationButton = button("Open notification settings") {
            openSettings(Reliability.notificationSettings(this), "notification")
        }
        page.addView(notificationButton)
        refreshReliability()

        addSendWindowSection(page)
        addReminderSection(page)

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

    // ── Appointment reminders (reads the website's API) ──

    private fun addReminderSection(page: LinearLayout) {
        val settings = ReminderStore.load(this)
        reminderMinute = settings.minuteOfDay

        page.addView(text("Appointment reminders (website)", 17f, true))
        page.addView(text(
            "This phone has its own key, created inside Android's secure Keystore. The private key cannot leave the phone, so there is nothing to copy or store. " +
                "Copy the public key below into the website under Settings > SMS gateway (add device).",
            12f
        ))
        keyView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xFFEFEFEF.toInt())
            text = "Preparing key…"
        }
        page.addView(keyView)
        page.addView(button("Copy public key") {
            executor.execute {
                val pem = try { GatewayKeys.publicKeyPem() } catch (e: Exception) { null }
                runOnUiThread { if (pem != null) { copyText(pem); toast("Public key copied") } else toast("Could not read the key") }
            }
        })
        page.addView(button("Make a new key…") {
            AlertDialog.Builder(this)
                .setTitle("Make a new key?")
                .setMessage("The old key stops working immediately. You must register the new public key on the website before reminders work again.")
                .setPositiveButton("Make new key") { _, _ ->
                    executor.execute {
                        try {
                            GatewayKeys.regenerate()
                            GatewayLog.append(applicationContext, "Gateway key regenerated; register the new public key on the website")
                        } catch (e: Exception) {
                            GatewayLog.append(applicationContext, "Could not regenerate key: ${e.message}")
                        }
                        runOnUiThread { refreshKeyView(); refreshLogs() }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        refreshKeyView()

        page.addView(text("Website address", 13f, true))
        reminderUrl = edit("https://your-site.example.com").apply { setText(settings.serverUrl); setSingleLine(true) }
        page.addView(reminderUrl)

        page.addView(text("Which appointments", 13f, true))
        reminderDay = Spinner(this)
        reminderDay.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Today's appointments", "Tomorrow's appointments"))
        reminderDay.setSelection(settings.dayOffset)
        page.addView(reminderDay)
        reminderTimeButton = button("") {
            pickMinutes(reminderMinute) { minutes ->
                reminderMinute = minutes
                saveReminderSettings()
            }
        }
        page.addView(reminderTimeButton)

        page.addView(text("Message (tokens: {name} {fullname} {date} {time} {type} {provider})", 13f, true))
        reminderTemplate = edit("Reminder text").apply {
            setText(settings.template)
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        page.addView(reminderTemplate)
        page.addView(button("Reset message to default") { reminderTemplate.setText(ReminderRules.DEFAULT_TEMPLATE); saveReminderSettings() })

        page.addView(text("Send on", 13f, true))
        reminderSim = Spinner(this)
        reminderSim.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, SimChoice.entries.map { it.label })
        reminderSim.setSelection(settings.sim.ordinal)
        page.addView(reminderSim)

        page.addView(text("Testing with one customer", 13f, true))
        reminderPilot = edit("Pilot mobile (leave empty for everyone)").apply {
            setText(settings.pilotMobile)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        page.addView(reminderPilot)
        page.addView(text(
            "When filled in, only appointments for this mobile are requested from the website, and the phone checks the number again so nobody else can be texted even if the website ignores the filter.",
            12f
        ))
        reminderDry = CheckBox(this).apply {
            text = "Dry run: write to the log what would be sent, but do not send"
            isChecked = settings.dryRun
        }
        page.addView(reminderDry)
        reminderEnabled = CheckBox(this).apply {
            text = "Send reminders automatically every day"
            isChecked = settings.enabled
        }
        page.addView(reminderEnabled)

        reminderSummary = text("", 12f)
        page.addView(reminderSummary)

        page.addView(button("Save reminder settings") { saveReminderSettings(); toast("Saved") })
        page.addView(button("Check appointments now (dry run)") {
            saveReminderSettings()
            ReminderRunner.runAsync(this, ReminderTrigger.MANUAL_DRY_RUN) { runOnUiThread { refreshLogs(); refreshReminderSummary() } }
            toast("Checking…")
        })
        page.addView(button("Send reminders now") { confirmSendRemindersNow() })
        page.addView(button("Forget which appointments were already reminded") {
            ReminderStore.clearLedger(this)
            appendLog("Cleared the list of appointments already reminded")
            toast("Cleared")
        })

        // Listeners go on after the initial values are in, so setting them does not trigger saves.
        reminderEnabled.setOnCheckedChangeListener { _, _ -> saveReminderSettings() }
        reminderDry.setOnCheckedChangeListener { _, _ -> saveReminderSettings() }
        val onPick = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                saveReminderSettings()
            }
        }
        reminderDay.onItemSelectedListener = onPick
        reminderSim.onItemSelectedListener = onPick
        for (field in listOf(reminderUrl, reminderPilot, reminderTemplate)) {
            field.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveReminderSettings() }
        }
        updateReminderTimeButton()
        refreshReminderSummary()
    }

    private fun refreshKeyView() {
        executor.execute {
            val shown = try {
                "Key id: ${GatewayKeys.keyId()}\n\n${GatewayKeys.publicKeyPem().trim()}"
            } catch (e: Exception) {
                "Could not create the key: ${e.javaClass.simpleName}: ${e.message}"
            }
            runOnUiThread { keyView.text = shown }
        }
    }

    private fun readReminderSettings() = ReminderSettings(
        serverUrl = reminderUrl.text.toString().trim(),
        enabled = reminderEnabled.isChecked,
        minuteOfDay = reminderMinute,
        dayOffset = reminderDay.selectedItemPosition.coerceIn(0, 1),
        template = reminderTemplate.text.toString().trim().ifBlank { ReminderRules.DEFAULT_TEMPLATE },
        sim = SimChoice.entries.getOrElse(reminderSim.selectedItemPosition) { SimChoice.DEFAULT },
        pilotMobile = reminderPilot.text.toString().trim(),
        dryRun = reminderDry.isChecked
    )

    private fun saveReminderSettings() {
        ReminderStore.save(this, readReminderSettings())
        ReminderScheduler.arm(this)
        updateReminderTimeButton()
        refreshReminderSummary()
    }

    private fun updateReminderTimeButton() {
        reminderTimeButton.text = "Reminder time: ${clock(reminderMinute)} (tap to change)"
    }

    private fun refreshReminderSummary() {
        val s = ReminderStore.load(this)
        val lines = ArrayList<String>()
        val day = if (s.dayOffset == 0) "today's" else "tomorrow's"
        lines.add(
            if (s.enabled) "Automatic reminders are ON: every day at ${clock(s.minuteOfDay)} for $day appointments."
            else "Automatic reminders are OFF."
        )
        if (GatewayClient.endpointFor(s.serverUrl) == null) lines.add("Enter your website's https:// address above.")
        if (s.dryRun) lines.add("Dry run is ON: nothing is actually texted.")
        if (s.pilotMobile.isNotBlank()) lines.add("Pilot mode: only ${ContactBook.masked(s.pilotMobile)} is fetched or texted.")
        else lines.add("No pilot number set: reminders go to every customer with an appointment.")
        val window = SendWindowStore.load(this)
        if (s.enabled && !SendWindow.isAllowed(window, ReminderScheduler.nextOccurrence(s.minuteOfDay, System.currentTimeMillis()))) {
            lines.add("Warning: ${clock(s.minuteOfDay)} is outside your safe sending times, so the automatic run will be ${window.behaviour.label.lowercase(Locale.getDefault())}.")
        }
        val last = ReminderStore.lastRun(this)
        if (last.isNotBlank()) lines.add("Last run: $last")
        reminderSummary.text = lines.joinToString("\n")
    }

    private fun confirmSendRemindersNow() {
        saveReminderSettings()
        val s = ReminderStore.load(this)
        val day = if (s.dayOffset == 0) "today" else "tomorrow"
        val who = if (s.pilotMobile.isBlank()) "EVERY customer with an appointment $day" else "the pilot mobile ${ContactBook.masked(s.pilotMobile)} only"
        val what = if (s.dryRun) "Dry run is on, so this only writes to the log." else "This sends real SMS messages to $who."
        AlertDialog.Builder(this)
            .setTitle("Send reminders now?")
            .setMessage("$what\nSafe sending times are ignored for this button. Anyone already reminded is skipped.")
            .setPositiveButton(if (s.dryRun) "Run" else "Send") { _, _ ->
                ReminderRunner.runAsync(this, ReminderTrigger.MANUAL_SEND) { runOnUiThread { refreshLogs(); refreshReminderSummary() } }
                toast("Working…")
            }
            .setNegativeButton("Cancel", null)
            .show()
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

    private fun addSendWindowSection(page: LinearLayout) {
        sendWindow = SendWindowStore.load(this)
        page.addView(text("Safe sending times", 17f, true))
        sendWindowSummary = text("", 12f)
        page.addView(sendWindowSummary)

        val enabledBox = CheckBox(this).apply {
            text = "Only send automated messages during allowed times"
            isChecked = sendWindow.enabled
        }
        enabledBox.setOnCheckedChangeListener { _, checked -> updateSendWindow { it.copy(enabled = checked) } }
        page.addView(enabledBox)

        sendWindowFrom = button("") {
            pickMinutes(sendWindow.startMinute) { minutes ->
                updateSendWindow { it.copy(startMinute = minutes) }
                updateSendWindowButtons()
            }
        }
        sendWindowUntil = button("") {
            pickMinutes(sendWindow.endMinute) { minutes ->
                updateSendWindow { it.copy(endMinute = minutes) }
                updateSendWindowButtons()
            }
        }
        page.addView(sendWindowFrom)
        page.addView(sendWindowUntil)

        page.addView(text("Allowed days", 13f, true))
        val dayOrder = listOf(
            Calendar.MONDAY to "Mon", Calendar.TUESDAY to "Tue", Calendar.WEDNESDAY to "Wed", Calendar.THURSDAY to "Thu",
            Calendar.FRIDAY to "Fri", Calendar.SATURDAY to "Sat", Calendar.SUNDAY to "Sun"
        )
        for (rowDays in dayOrder.chunked(4)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((day, label) in rowDays) {
                val box = CheckBox(this).apply {
                    text = label
                    isChecked = day in sendWindow.days
                }
                box.setOnCheckedChangeListener { _, checked ->
                    updateSendWindow { it.copy(days = if (checked) it.days + day else it.days - day) }
                }
                row.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            page.addView(row)
        }

        page.addView(text("If a send comes due outside allowed times", 13f, true))
        val behaviourSpinner = Spinner(this)
        behaviourSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, BlockedBehaviour.entries.map { it.label })
        behaviourSpinner.setSelection(sendWindow.behaviour.ordinal)
        behaviourSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = BlockedBehaviour.entries[position]
                if (chosen != sendWindow.behaviour) updateSendWindow { it.copy(behaviour = chosen) }
            }
        })
        page.addView(behaviourSpinner)
        page.addView(text(
            "Times use this phone's time zone. These rules apply to automated sends. The manual test buttons and Send now ignore them.",
            12f
        ))
        updateSendWindowButtons()
        refreshSendWindowSummary()
    }

    private fun updateSendWindow(change: (SendWindowSettings) -> SendWindowSettings) {
        sendWindow = change(sendWindow)
        SendWindowStore.save(this, sendWindow)
        refreshSendWindowSummary()
    }

    private fun clock(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)

    private fun updateSendWindowButtons() {
        sendWindowFrom.text = "Allowed from: ${clock(sendWindow.startMinute)} (tap to change)"
        sendWindowUntil.text = "Allowed until: ${clock(sendWindow.endMinute)} (tap to change)"
    }

    private fun pickMinutes(current: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(this, { _, hour, minute -> onPicked(hour * 60 + minute) }, current / 60, current % 60, true).show()
    }

    private fun refreshSendWindowSummary() {
        val s = sendWindow
        val dayNames = listOf(
            Calendar.MONDAY to "Mon", Calendar.TUESDAY to "Tue", Calendar.WEDNESDAY to "Wed", Calendar.THURSDAY to "Thu",
            Calendar.FRIDAY to "Fri", Calendar.SATURDAY to "Sat", Calendar.SUNDAY to "Sun"
        )
        sendWindowSummary.text = when {
            !s.enabled -> "Safe sending times are OFF. Automated messages can be sent at any time."
            s.days.isEmpty() -> "No days are allowed, so automated messages will never be sent while this is on."
            else -> {
                val days = if (s.days.size == 7) "every day" else dayNames.filter { it.first in s.days }.joinToString(", ") { it.second }
                val hours = if (s.startMinute == s.endMinute) "at any hour" else "between ${clock(s.startMinute)} and ${clock(s.endMinute)}"
                "Automated messages are only sent on $days $hours (${TimeZone.getDefault().id}). Outside that: ${s.behaviour.label.lowercase(Locale.getDefault())}."
            }
        }
    }

    private fun refreshReliability() {
        val exact = Reliability.exactAlarmsAllowed(this)
        val battery = Reliability.batteryUnrestricted(this)
        val notifications = Reliability.notificationsEnabled(this)
        exactAlarmButton.visibility = if (exact) View.GONE else View.VISIBLE
        batteryButton.visibility = if (battery) View.GONE else View.VISIBLE
        notificationButton.visibility = if (notifications) View.GONE else View.VISIBLE
        fun mark(ok: Boolean) = if (ok) "OK" else "NOT SET"
        reliabilityStatus.text = "Exact alarms: ${mark(exact)}\nBattery unrestricted: ${mark(battery)}\nNotifications: ${mark(notifications)}\n" +
            if (exact && battery) {
                "Scheduled sends should fire on time. Samsung phones also have a separate list: Settings > Battery > Background usage limits. Make sure this app is not under Sleeping apps or Deep sleeping apps."
            } else {
                "Without exact alarms and unrestricted battery, Android can delay scheduled sends by hours, especially overnight. The log shows how late each send fired."
            }
    }

    private fun openSettings(intent: Intent?, what: String) {
        if (intent == null) {
            toast("Not needed on this Android version")
            return
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            appendLog("Could not open $what settings: ${e.message}")
            toast("Could not open that settings screen; set it manually in Android app settings")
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
            val base = when {
                s.enabled -> "Next: ${formatTime(s.nextRun)}"
                s.retryAt > 0L -> ""
                s.frequency == Frequency.ONCE && s.lastRun > 0 -> "Finished"
                else -> "Paused"
            }
            val held = if (s.retryAt > 0L) "Held until ${formatTime(s.retryAt)} (outside allowed sending times)" else ""
            val state = listOf(base, held).filter { it.isNotEmpty() }.joinToString("\n")
            val last = if (s.lastRun > 0) "\nLast: ${formatTime(s.lastRun)} · ${s.lastStatus}" else ""
            scheduleList.addView(text(
                "${s.nickname.ifBlank { masked(s.number) }} (${masked(s.number)}) · ${s.frequency.label} · ${s.sim.label}\n\"${s.template}\"\n$state$last",
                13f
            ))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val weight = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
            row.addView(button(if (s.enabled || s.retryAt > 0L) "Pause" else "Resume") { toggleSchedule(s.id) }, weight())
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
        val updated = if (current.enabled || current.retryAt > 0L) {
            // Pausing also drops a send that was being held for retry.
            current.copy(enabled = false, retryAt = 0L)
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

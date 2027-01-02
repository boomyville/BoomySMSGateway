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
import java.time.LocalDate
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
    private lateinit var reminderSummary: TextView
    private var scheduleStart: Calendar = defaultStart()
    private var testStart: Calendar = Calendar.getInstance().apply {
        add(Calendar.MINUTE, 2)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    private lateinit var testNumber: EditText
    private lateinit var testMessage: EditText
    private lateinit var testStartButton: Button
    private lateinit var testInterval: Spinner
    private lateinit var testRepeat: Spinner
    private lateinit var testCount: EditText
    private lateinit var testReport: TextView

    private val SUMMARY_SAMPLE = listOf(
        ApiAppointment(1, "2027-01-05T09:30:00+11:00", "booked", "Eye test", "Dr Optic", "Jane Citizen", "0412 345 678"),
        ApiAppointment(2, "2027-01-05T10:15:00+11:00", "confirmed", "Eye test", "Dr Optic", "Tom Brown", "0498 765 432"),
        ApiAppointment(3, "2027-01-05T14:00:00+11:00", "booked", "Contact lens", "Dr Optic", "Mei Lin Wong", "0400 111 222")
    )

    private val templates = listOf(
        "Choose a template…",
        "Boomy test: this is a test SMS. No action is required.",
        "Appointment reminder: this is a test reminder for your upcoming appointment.",
        "Hello {name}, this is a message from Boomy.",
        "Custom message"
    )

    // ── Screens: Home, Live, Test, Dev ──

    private enum class Screen { HOME, LIVE, SUMMARY, TEST, DEV }

    private var screen = Screen.HOME
    /** Saves any text boxes on the current screen; called before leaving it or when the app is paused. */
    private var flushEdits: (() -> Unit)? = null
    private var banner: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rotating the phone recreates the activity; stay on the same screen.
        val saved = savedInstanceState?.getString("screen")
        show(Screen.entries.firstOrNull { it.name == saved } ?: Screen.HOME)
        appendLog("App started; Android ${android.os.Build.VERSION.RELEASE}; device ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        HeartbeatScheduler.arm(this)
        HeartbeatScheduler.sendIfStale(this)
        SummaryScheduler.arm(this)
    }

    override fun onPause() {
        flushEdits?.invoke()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        flushEdits?.invoke()
        super.onSaveInstanceState(outState)
        outState.putString("screen", screen.name)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (screen != Screen.HOME) show(Screen.HOME) else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        when (screen) {
            Screen.HOME -> show(Screen.HOME)
            Screen.LIVE -> {
                // The user may just have returned from a system settings screen.
                refreshReliability()
                Scheduler.rearmUpcoming(this)
                ReminderScheduler.arm(this) // exact alarms may just have been allowed
                refreshReminderSummary()
                refreshPermissionRow()
                refreshStatusSection()
                refreshLogs()
            }
            Screen.SUMMARY -> {
                SummaryScheduler.arm(this) // exact alarms may just have been allowed
                refreshPermissionRow()
                refreshSummaryStatus()
                refreshLogs()
            }
            Screen.TEST -> {
                refreshReminderSummary()
                refreshPermissionRow()
                refreshLogs()
            }
            Screen.DEV -> {
                refreshLogs()
                refreshSimSection()
                refreshSchedules()
                refreshScheduleTest()
                refreshReliability()
                Scheduler.rearmUpcoming(this)
                ReminderScheduler.arm(this)
            }
        }
    }

    private fun show(target: Screen) {
        flushEdits?.invoke()
        flushEdits = null
        banner = null
        screen = target
        val scroll = ScrollView(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        scroll.addView(page)
        setContentView(scroll)
        when (target) {
            Screen.HOME -> buildHome(page)
            Screen.LIVE -> buildLive(page)
            Screen.SUMMARY -> buildSummary(page)
            Screen.TEST -> buildTest(page)
            Screen.DEV -> buildDev(page)
        }
    }

    private fun subHeader(page: LinearLayout, title: String, subtitle: String) {
        page.addView(button("\u2039  Back to home") { show(Screen.HOME) })
        page.addView(text(title, 24f, true))
        page.addView(text(subtitle, 13f))
    }

    // ── Home ──

    private fun buildHome(page: LinearLayout) {
        page.addView(text("Boomy SMS Gateway", 26f, true))
        page.addView(text("Version ${appVersion()}", 12f))
        page.addSpaced(newBanner(), 6)
        page.addSpaced(bigButton("Live", "Real reminders to customers: schedule, message, connection", COLOR_LIVE) { show(Screen.LIVE) }, 16)
        page.addSpaced(bigButton("Daily summary", "One text each morning to a staff mobile: the day's appointments", COLOR_SUMMARY) { show(Screen.SUMMARY) }, 12)
        page.addSpaced(bigButton("Test", "Try it on one pilot customer, or do a dry run", COLOR_TEST) { show(Screen.TEST) }, 12)
        page.addSpaced(bigButton("Dev", "Diagnostics: manual SMS, schedules, internet test, logs", COLOR_DEV) { show(Screen.DEV) }, 12)
        val last = ReminderStore.lastRun(this)
        if (last.isNotBlank()) page.addSpaced(text("Last reminder run: $last", 12f), 12)
    }

    private fun appVersion(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    // ── Live ──

    private fun buildLive(page: LinearLayout) {
        subHeader(page, "Live reminders", "The real thing: texts customers about their appointments.")
        page.addSpaced(newBanner(), 6)
        val settings = ReminderStore.load(this)

        if (isTestMode(settings)) {
            page.addView(text(
                "Reminders are still in test mode (dry run and/or a pilot mobile, set on the Test screen). Going live sends to every customer.",
                12f
            ))
            page.addView(button("Go live: turn off dry run and pilot\u2026") { confirmGoLive() })
        }

        addPermissionRow(page)

        page.addView(section("Schedule"))
        val enabledBox = CheckBox(this).apply {
            text = "Send reminders automatically every day"
            isChecked = settings.enabled
        }
        enabledBox.setOnCheckedChangeListener { box, checked ->
            val now = ReminderStore.load(this)
            if (checked && !isTestMode(now)) {
                // Going from off to really texting everyone deserves a second look.
                box.setOnCheckedChangeListener(null)
                box.isChecked = false
                AlertDialog.Builder(this)
                    .setTitle("Turn on live reminders?")
                    .setMessage("Every day at ${clock(now.minuteOfDay)} this phone will text EVERY customer with ${if (now.dayOffset == 0) "an appointment today" else "an appointment tomorrow"}.")
                    .setPositiveButton("Turn on") { _, _ -> updateReminder { it.copy(enabled = true) }; show(Screen.LIVE) }
                    .setNegativeButton("Cancel") { _, _ -> show(Screen.LIVE) }
                    .show()
            } else {
                updateReminder { it.copy(enabled = checked) }
            }
        }
        page.addView(enabledBox)
        page.addView(daySpinner(settings))
        page.addView(reminderTimeButton(settings))
        page.addView(text("Send on", 13f, true))
        page.addView(reminderSimSpinner(settings))

        page.addView(section("Message"))
        page.addView(text("Tokens: {name} {fullname} {date} {time} {type} {provider}", 12f))
        val template = edit("Reminder text").apply {
            setText(settings.template)
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        page.addView(template)
        val preview = text("", 12f)
        fun refreshPreview() { preview.text = "Preview (sample customer): " + previewOf(template.text.toString()) }
        refreshPreview()
        template.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refreshPreview() }
        })
        page.addView(preview)
        page.addView(button("Reset message to default") { template.setText(ReminderRules.DEFAULT_TEMPLATE) })

        addSendWindowSection(page)

        page.addView(section("Connection to the website"))
        page.addView(text(
            "This phone has its own key, created inside Android's secure Keystore. The private key cannot leave the phone, so there is nothing to copy or store. " +
                "Copy the public key below into the website under Settings > SMS gateway (add device).",
            12f
        ))
        val url = edit("https://your-site.example.com").apply { setText(settings.serverUrl); setSingleLine(true) }
        page.addView(text("Website address", 13f, true))
        page.addView(url)
        addKeyControls(page)
        addStatusSection(page)

        addReliabilitySection(page)

        page.addView(section("Run now"))
        reminderSummary = text("", 12f)
        page.addView(reminderSummary)
        page.addView(button("Send reminders now") { confirmSendRemindersNow(fromTest = false) })

        addLogSection(page)

        flushEdits = {
            updateReminder {
                it.copy(
                    serverUrl = url.text.toString().trim(),
                    template = template.text.toString().trim().ifBlank { ReminderRules.DEFAULT_TEMPLATE }
                )
            }
        }
        for (field in listOf(url, template)) {
            field.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) flushEdits?.invoke() }
        }
        refreshReminderSummary()
    }

    private fun confirmGoLive() {
        val s = ReminderStore.load(this)
        val day = if (s.dayOffset == 0) "today" else "tomorrow"
        AlertDialog.Builder(this)
            .setTitle("Go live?")
            .setMessage("This turns off dry run and clears the pilot mobile. From then on, reminders go to EVERY customer with an appointment $day. Nothing is sent until you turn on automatic sending or press Send reminders now.")
            .setPositiveButton("Go live") { _, _ ->
                updateReminder { it.copy(dryRun = false, pilotMobile = "") }
                appendLog("Reminders switched from test mode to live (dry run off, pilot cleared)")
                show(Screen.LIVE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Daily summary ──

    private lateinit var summaryStatus: TextView

    private fun updateSummary(change: (SummarySettings) -> SummarySettings) {
        val old = SummaryStore.load(this)
        val new = change(old)
        if (new == old) return
        SummaryStore.save(this, new)
        SummaryScheduler.arm(this)
        if (::summaryStatus.isInitialized) refreshSummaryStatus()
    }

    private fun buildSummary(page: LinearLayout) {
        subHeader(page, "Daily summary", "Texts ONE staff mobile a list of the day's appointments, each as a time and a first name. Surnames, numbers and details are left out.")
        val s = SummaryStore.load(this)

        addPermissionRow(page)

        page.addView(section("Who gets it"))
        val number = edit("Staff mobile, e.g. 0412 345 678").apply {
            setText(s.number)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setSingleLine(true)
        }
        page.addView(number)
        page.addView(text("Sent from the same SIM as appointment reminders (Live screen). The appointments come from the website connection set up on the Live screen.", 12f))

        page.addView(section("When"))
        val enabledBox = CheckBox(this).apply {
            text = "Send the summary automatically every day"
            isChecked = s.enabled
        }
        enabledBox.setOnCheckedChangeListener { _, checked ->
            if (checked && ReminderRules.smsNumber(number.text.toString()) == null) {
                enabledBox.isChecked = false
                toast("Enter the staff mobile first")
                return@setOnCheckedChangeListener
            }
            updateSummary { it.copy(enabled = checked, number = number.text.toString().trim()) }
        }
        page.addView(enabledBox)
        page.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Today's appointments", "Tomorrow's appointments"))
            setSelection(s.dayOffset.coerceIn(0, 1))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    updateSummary { it.copy(dayOffset = position.coerceIn(0, 1)) }
                }
            }
        })
        val timeButton = Button(this).apply { isAllCaps = false }
        fun timeLabel(minutes: Int) = "Send at: ${clock(minutes)} (tap to change)"
        timeButton.text = timeLabel(s.minuteOfDay)
        timeButton.setOnClickListener {
            pickMinutes(SummaryStore.load(this).minuteOfDay) { minutes ->
                updateSummary { it.copy(minuteOfDay = minutes) }
                timeButton.text = timeLabel(minutes)
            }
        }
        page.addView(timeButton)
        val dryBox = CheckBox(this).apply {
            text = "Dry run: write the summary to the log but send nothing"
            isChecked = s.dryRun
        }
        dryBox.setOnCheckedChangeListener { _, checked -> updateSummary { it.copy(dryRun = checked) } }
        page.addView(dryBox)
        page.addView(text("Automatic sends obey Safe sending times (Live screen) and send each day at most once. If the phone is off at the chosen time, that day is skipped.", 12f))

        page.addView(section("Example"))
        page.addView(text(SummaryRules.body(LocalDate.now().plusDays(s.dayOffset.toLong()), SUMMARY_SAMPLE), 13f))

        page.addView(section("Try it"))
        page.addView(button("Preview today's summary (sends nothing)") {
            flushEdits?.invoke()
            toast("Checking\u2026")
            executor.execute {
                val result = SummaryRunner.preview(applicationContext)
                runOnUiThread {
                    val (title, body) = when (result) {
                        is SummaryPreview.Ready -> "Summary for ${result.date}" to result.text
                        is SummaryPreview.Failed -> "Could not get the appointments" to result.message
                    }
                    AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("OK", null).show()
                }
            }
        })
        page.addView(button("Send summary now\u2026") { confirmSendSummaryNow() })

        page.addView(section("Status"))
        summaryStatus = text("", 12f)
        page.addView(summaryStatus)

        addLogSection(page)

        flushEdits = { updateSummary { it.copy(number = number.text.toString().trim()) } }
        number.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) flushEdits?.invoke() }
        refreshSummaryStatus()
    }

    private fun confirmSendSummaryNow() {
        flushEdits?.invoke()
        val s = SummaryStore.load(this)
        val number = ReminderRules.smsNumber(s.number)
        if (number == null) {
            toast("Enter the staff mobile first")
            return
        }
        val day = if (s.dayOffset == 0) "today's" else "tomorrow's"
        val already = if (SummaryStore.lastSentDate(this) == SummaryRunner.targetFor(s).toString() && !s.dryRun)
            "\nA summary for that day was already sent; this sends another." else ""
        val what = if (s.dryRun) "Dry run is on, so this only writes to the log." else "This texts $day appointments (times and first names) to ${ContactBook.masked(number)}."
        AlertDialog.Builder(this)
            .setTitle("Send summary now?")
            .setMessage("$what\nSafe sending times are ignored for this button.$already")
            .setPositiveButton(if (s.dryRun) "Run" else "Send") { _, _ ->
                SummaryRunner.runAsync(this, SummaryTrigger.MANUAL_SEND) { runOnUiThread { refreshLogs(); refreshSummaryStatus() } }
                toast("Working\u2026")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshSummaryStatus() {
        if (!::summaryStatus.isInitialized) return
        val s = SummaryStore.load(this)
        val lines = ArrayList<String>()
        if (GatewayClient.endpointFor(ReminderStore.load(this).serverUrl) == null) lines.add("Enter your website's https:// address on the Live screen.")
        val next = SummaryScheduler.nextRun(this)
        lines.add(if (next != null) "Next automatic summary: ${SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(next))}${if (s.dryRun) " (dry run)" else ""}" else "Automatic sending is off.")
        val window = SendWindowStore.load(this)
        if (next != null && !SendWindow.isAllowed(window, next)) {
            lines.add("Warning: ${clock(s.minuteOfDay)} is outside your safe sending times, so the automatic run will be ${window.behaviour.label.lowercase(Locale.getDefault())}.")
        }
        val last = SummaryStore.lastRun(this)
        lines.add(if (last.isNotBlank()) "Last run: $last" else "No summary run yet.")
        summaryStatus.text = lines.joinToString("\n")
    }

    // ── Test ──

    private fun buildTest(page: LinearLayout) {
        subHeader(page, "Test reminders", "Safe checks before going live. Nothing here can reach other customers.")
        page.addSpaced(newBanner(), 6)
        val settings = ReminderStore.load(this)

        addPermissionRow(page)

        page.addView(section("Who and what"))
        page.addView(text(
            "With a pilot mobile set, only that customer's appointments are requested from the website, and the phone checks the number again so nobody else can be texted even if the website ignores the filter.",
            12f
        ))
        val pilot = edit("Pilot mobile (leave empty for everyone)").apply {
            setText(settings.pilotMobile)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        page.addView(pilot)
        page.addView(daySpinner(settings))
        val dry = CheckBox(this).apply {
            text = "Dry run: write to the log what would be sent, but do not send"
            isChecked = settings.dryRun
        }
        dry.setOnCheckedChangeListener { _, checked -> updateReminder { it.copy(dryRun = checked) } }
        page.addView(dry)
        page.addView(text("Message (edit it on the Live screen): " + previewOf(settings.template), 12f))

        page.addView(section("Try it"))
        reminderSummary = text("", 12f)
        page.addView(reminderSummary)
        page.addView(button("1. Check appointments now (dry run)") {
            flushEdits?.invoke()
            ReminderRunner.runAsync(this, ReminderTrigger.MANUAL_DRY_RUN) { runOnUiThread { refreshLogs(); refreshReminderSummary() } }
            toast("Checking\u2026")
        })
        page.addView(button("2. Send to the pilot mobile now") { confirmSendRemindersNow(fromTest = true) })
        page.addView(button("Forget which appointments were already reminded") {
            ReminderStore.clearLedger(this)
            appendLog("Cleared the list of appointments already reminded")
            toast("Cleared")
        })
        page.addView(text(
            "Each appointment is only reminded once. If you want to test the same appointment again, forget the list first.",
            12f
        ))

        addLogSection(page)

        flushEdits = { updateReminder { it.copy(pilotMobile = pilot.text.toString().trim()) } }
        pilot.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) flushEdits?.invoke() }
        refreshReminderSummary()
    }

    // ── Dev ──

    private fun buildDev(page: LinearLayout) {
        subHeader(page, "Dev tools", "Manual sending, schedules, diagnostics and the log.")

        page.addView(section("Recipient"))
        numberInput = edit("Mobile number, e.g. +61412345678")
        page.addView(numberInput)
        nicknameInput = edit("Nickname (optional)")
        page.addView(nicknameInput)
        page.addView(button("Save number to address book") { saveContact() })
        page.addView(section("Saved contacts"))
        contactSpinner = Spinner(this)
        page.addView(contactSpinner)
        page.addView(button("Use selected contact") { useSelectedContact() })

        page.addView(section("Message"))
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

        page.addView(section("Send from SIM"))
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

        addReliabilitySection(page)

        page.addView(section("Scheduled messages"))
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

        addScheduleTestSection(page)

        page.addView(section("Internet diagnostics"))
        page.addView(button("Test HTTPS access to Google") { testInternet() })
        page.addView(button("Copy curl command") {
            copyText("curl -i --max-time 15 https://www.google.com/generate_204")
            appendLog("Copied curl equivalent for Google HTTPS connectivity test")
        })
        page.addView(text(
            "Direct SMS requires Android's SEND_SMS permission and a working SIM. A successful submission callback is not proof of delivery. The Open SMS app option is the manual fallback.",
            12f
        ))
        addLogSection(page)
        refreshContacts()
    }

    private lateinit var statusView: TextView

    /** Whether the website is hearing from this phone, and whether reminder results are getting through. */
    private fun addStatusSection(page: LinearLayout) {
        page.addView(section("Status reports to the website"))
        page.addView(text(
            "The phone regularly tells the website it is alive and healthy, and after each reminder it reports sent, delivered or failed so the calendar can show it. No names, numbers or message text are sent. " +
                "The website can also ask this phone to run the reminders or the daily summary now. It only picks the job: the phone uses its own saved settings (including dry run) and the next check-in is when it finds out. " +
                "The website must allow it for this phone (Settings > SMS gateway).",
            12f
        ))
        val box = CheckBox(this).apply {
            text = "Report status to the website"
            isChecked = StatusStore.enabled(this@MainActivity)
        }
        box.setOnCheckedChangeListener { _, checked ->
            StatusStore.setEnabled(this, checked)
            HeartbeatScheduler.arm(this)
            if (checked) HeartbeatScheduler.sendIfStale(this, olderThanMs = 0L)
            refreshStatusSection()
        }
        page.addView(box)
        page.addView(text("Check in with the website every", 13f, true))
        page.addView(Spinner(this).apply {
            val choices = StatusStore.INTERVAL_CHOICES
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, choices.map { if (it == 1) "1 minute" else "$it minutes" })
            setSelection(choices.indexOf(StatusStore.intervalMinutes(this@MainActivity)).coerceAtLeast(choices.indexOf(StatusStore.DEFAULT_INTERVAL)))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val minutes = choices[position]
                    if (minutes == StatusStore.intervalMinutes(this@MainActivity)) return
                    StatusStore.setIntervalMinutes(this@MainActivity, minutes)
                    HeartbeatScheduler.arm(this@MainActivity)
                    appendLog("Check-in interval set to $minutes minute(s)")
                }
            }
        })
        page.addView(text("Shorter means the website's \"run now\" buttons act sooner but uses more battery and data. 5 minutes is a good balance.", 12f))
        val logBox = CheckBox(this).apply {
            text = "Upload phone log (numbers masked, no message text)"
            isChecked = StatusStore.uploadLogs(this@MainActivity)
        }
        logBox.setOnCheckedChangeListener { _, checked -> StatusStore.setUploadLogs(this, checked) }
        page.addView(logBox)
        statusView = text("", 12f)
        page.addView(statusView)
        page.addView(button("Send status now") {
            toast("Sending\u2026")
            executor.execute {
                val outcome = Heartbeat.send(applicationContext)
                runOnUiThread { toast(outcome); refreshStatusSection(); refreshLogs() }
            }
        })
        page.addView(button("Send waiting reminder results now") {
            executor.execute {
                val outcome = ReportSender.flush(applicationContext)
                runOnUiThread { toast(outcome); refreshStatusSection() }
            }
        })
        refreshStatusSection()
    }

    private fun refreshStatusSection() {
        if (!::statusView.isInitialized) return
        val at = StatusStore.lastHeartbeatAt(this)
        val beat = when {
            !StatusStore.enabled(this) -> "Status reporting is off."
            at == 0L -> "No heartbeat sent yet."
            else -> "Last heartbeat ${SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(at))}: ${StatusStore.lastHeartbeatText(this)}"
        }
        val reports = StatusStore.lastReportText(this).ifBlank { "No reminder results sent yet." }
        val cmd = StatusStore.commandText(this).ifBlank { "No requests from the website yet." }
        val upload = if (StatusStore.uploadLogs(this)) StatusStore.lastLogUploadText(this).ifBlank { "Phone log not uploaded yet." } else "Phone log upload is off."
        statusView.text = "$beat\n$reports\nWaiting to send: ${ReportTracker.pendingCount(this)} reminder result(s)\nLast website request: $cmd\n$upload"
    }

    private fun addReliabilitySection(page: LinearLayout) {
        page.addView(section("Reliable scheduling"))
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
    }

    private fun addLogSection(page: LinearLayout) {
        page.addView(section("Diagnostics log"))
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
        refreshLogs()
    }

    // ── Reschedule test: does Android delay or block repeated alarms? ──

    private val testIntervals = listOf(5, 15, 30, 60, 120)

    private fun addScheduleTestSection(page: LinearLayout) {
        page.addView(section("Reschedule test"))
        page.addView(text(
            "Checks whether Android lets this app's repeating alarms fire on time. It uses the same alarm chain as real scheduled messages " +
                "(each run sets the next one), sends a real SMS to the number below, and records how late every run was. " +
                "It ignores safe sending times, and uses the SIM chosen under Send from SIM. Carrier charges may apply.",
            12f
        ))
        testNumber = edit("Test mobile number").apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.getString("test_number", "").orEmpty())
        }
        page.addView(testNumber)
        testMessage = edit("Test message").apply {
            setText(prefs.getString("test_message", "Boomy schedule test {n} (due {time})").orEmpty())
            minLines = 2
            gravity = android.view.Gravity.TOP
        }
        page.addView(testMessage)
        page.addView(text("{n} is the run number and {time} is the time it was due.", 12f))
        testStartButton = button("") {
            pickDateTime(testStart) { picked ->
                testStart = picked
                updateTestStartButton()
            }
        }
        page.addView(testStartButton)
        updateTestStartButton()

        page.addView(text("Repeat every", 13f, true))
        testInterval = Spinner(this)
        testInterval.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, testIntervals.map { if (it < 60) "$it minutes" else "${it / 60} hour${if (it >= 120) "s" else ""}" })
        testInterval.setSelection(testIntervals.indexOf(prefs.getInt("test_interval", 60)).coerceAtLeast(0))
        page.addView(testInterval)
        page.addView(text("How many times", 13f, true))
        testRepeat = Spinner(this)
        testRepeat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Once", "A set number of times", "Ongoing until I stop it"))
        testRepeat.setSelection(prefs.getInt("test_repeat", 1).coerceIn(0, 2))
        page.addView(testRepeat)
        testCount = edit("Number of messages").apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("test_count", 6).toString())
        }
        page.addView(testCount)

        page.addView(button("Start test\u2026") { confirmStartScheduleTest() })
        testReport = text("", 12f)
        page.addView(testReport)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val weight = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        row.addView(button("Refresh") { refreshScheduleTest() }, weight())
        row.addView(button("Stop") { stopScheduleTest() }, weight())
        row.addView(button("Clear") { clearScheduleTest() }, weight())
        page.addView(row)
        page.addView(button("Copy report") { copyText(testReport.text.toString()); toast("Report copied") })
        refreshScheduleTest()
    }

    private fun updateTestStartButton() {
        testStartButton.text = "First message: ${formatTime(testStart.timeInMillis)} (tap to change)"
    }

    /** Date then time picker for an arbitrary starting value. */
    private fun pickDateTime(initial: Calendar, onPicked: (Calendar) -> Unit) {
        DatePickerDialog(this, { _, year, month, day ->
            TimePickerDialog(this, { _, hour, minute ->
                onPicked(Calendar.getInstance().apply {
                    set(year, month, day, hour, minute, 0)
                    set(Calendar.MILLISECOND, 0)
                })
            }, initial.get(Calendar.HOUR_OF_DAY), initial.get(Calendar.MINUTE), true).show()
        }, initial.get(Calendar.YEAR), initial.get(Calendar.MONTH), initial.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun confirmStartScheduleTest() {
        val number = ReminderRules.smsNumber(testNumber.text.toString())
        val message = testMessage.text.toString().trim()
        val repeat = testRepeat.selectedItemPosition.coerceIn(0, 2)
        val count = testCount.text.toString().trim().toIntOrNull() ?: 0
        val minutes = testIntervals.getOrElse(testInterval.selectedItemPosition) { 60 }
        when {
            number == null -> return toast("Enter the mobile number to text")
            message.isBlank() -> return toast("Enter a test message")
            repeat == 1 && count !in 1..ScheduleTestLogic.MAX_RUNS -> return toast("Number of messages must be 1 to ${ScheduleTestLogic.MAX_RUNS}")
            testStart.timeInMillis < System.currentTimeMillis() + 20_000L -> return toast("Pick a first-message time at least a minute from now")
        }
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_SCHEDULE)
            toast("Allow the permissions, then tap Start test again")
            return
        }
        val plan = when (repeat) {
            0 -> "1 message"
            1 -> "$count messages, one every $minutes minutes"
            else -> "a message every $minutes minutes until you press Stop (at most ${ScheduleTestLogic.MAX_RUNS})"
        }
        AlertDialog.Builder(this)
            .setTitle("Start the reschedule test?")
            .setMessage("This sends real SMS to ${masked(number)}: $plan, starting ${formatTime(testStart.timeInMillis)}. The results show how late Android let each one fire. Carrier charges may apply.")
            .setPositiveButton("Start") { _, _ -> startScheduleTest(number, message, repeat, count, minutes) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startScheduleTest(number: String, message: String, repeat: Int, count: Int, minutes: Int) {
        prefs.edit()
            .putString("test_number", testNumber.text.toString().trim())
            .putString("test_message", message)
            .putInt("test_interval", minutes)
            .putInt("test_repeat", repeat)
            .putInt("test_count", count.coerceAtLeast(1))
            .apply()
        Scheduler.cancel(this, TEST_SCHEDULE_ID)
        ScheduleStore.remove(this, TEST_SCHEDULE_ID)
        ScheduleTestLog.clear(this, TEST_SCHEDULE_ID)
        val limit = when (repeat) {
            0 -> 1
            1 -> count
            else -> ScheduleTestLogic.MAX_RUNS
        }
        val schedule = Schedule(
            id = TEST_SCHEDULE_ID,
            number = number,
            nickname = "",
            template = message,
            sim = currentSimChoice(),
            frequency = Frequency.ONCE,
            nextRun = testStart.timeInMillis,
            enabled = true,
            isTest = true,
            intervalMinutes = if (limit == 1) 0L else minutes.toLong(),
            runLimit = limit
        )
        ScheduleStore.upsert(this, schedule)
        Scheduler.arm(this, schedule)
        appendLog("Reschedule test started: $limit run(s) to ${masked(number)}, every $minutes minutes, first ${formatTime(schedule.nextRun)} on ${schedule.sim.label}")
        appendLog("Test conditions: ${testEnvironment()}")
        refreshScheduleTest()
        toast("Test started. Leave the phone alone and check back later.")
    }

    private fun stopScheduleTest() {
        val s = ScheduleStore.get(this, TEST_SCHEDULE_ID) ?: return toast("No test to stop")
        Scheduler.cancel(this, s.id)
        ScheduleStore.update(this, s.id) { it.copy(enabled = false) }
        appendLog("Reschedule test stopped after ${s.runCount} slot(s)")
        refreshScheduleTest()
    }

    private fun clearScheduleTest() {
        Scheduler.cancel(this, TEST_SCHEDULE_ID)
        ScheduleStore.remove(this, TEST_SCHEDULE_ID)
        ScheduleTestLog.clear(this, TEST_SCHEDULE_ID)
        appendLog("Reschedule test results cleared")
        refreshScheduleTest()
    }

    private fun testEnvironment(): String {
        fun mark(ok: Boolean, good: String, bad: String) = if (ok) good else bad
        return "Exact alarms " + mark(Reliability.exactAlarmsAllowed(this), "allowed", "NOT allowed") +
            "; battery " + mark(Reliability.batteryUnrestricted(this), "unrestricted", "restricted (Android may delay alarms)") +
            "; notifications " + mark(Reliability.notificationsEnabled(this), "on", "off")
    }

    private fun refreshScheduleTest() {
        if (!::testReport.isInitialized) return
        val s = ScheduleStore.get(this, TEST_SCHEDULE_ID)
        if (s == null) {
            testReport.text = "No test recorded yet."
            return
        }
        val now = System.currentTimeMillis()
        val records = ScheduleTestLog.all(this, TEST_SCHEDULE_ID)
        val overdue = if (s.enabled && s.nextRun < now) now - s.nextRun else 0L
        val state = when {
            s.enabled -> "RUNNING. Next message due ${formatTime(s.nextRun)}."
            s.runLimit > 0 && s.runCount >= s.runLimit -> "FINISHED."
            else -> "STOPPED."
        }
        val planned = if (s.runLimit == ScheduleTestLogic.MAX_RUNS) 0 else s.runLimit
        val every = if (s.intervalMinutes > 0L) " every ${s.intervalMinutes} min" else ""
        testReport.text = "Test to ${masked(s.number)}$every: $state\n" +
            ScheduleTestLogic.report(records, planned, overdue, testEnvironment())
    }

    // ── Appointment reminders: shared pieces ──

    private fun isTestMode(s: ReminderSettings) = s.dryRun || s.pilotMobile.isNotBlank()

    /** Colour and text describing what the reminders will do right now. */
    private fun modeSummary(s: ReminderSettings): Pair<Int, String> {
        val day = if (s.dayOffset == 0) "today's" else "tomorrow's"
        val parts = ArrayList<String>()
        if (s.dryRun) parts.add("dry run, nothing is sent")
        if (s.pilotMobile.isNotBlank()) parts.add("only ${ContactBook.masked(s.pilotMobile)} is texted")
        val testParts = parts.joinToString("; ")
        return when {
            s.enabled && !isTestMode(s) ->
                COLOR_LIVE to "LIVE\nTexting every customer with $day appointments daily at ${clock(s.minuteOfDay)}."
            s.enabled ->
                COLOR_TEST to "TEST MODE\nThe daily run at ${clock(s.minuteOfDay)} is on, but $testParts."
            isTestMode(s) ->
                COLOR_TEST to "TEST MODE (automatic sending is off)\n${testParts.replaceFirstChar { it.uppercase() }}."
            else ->
                COLOR_DEV to "REMINDERS OFF\nNothing is sent automatically. Turn it on under Live."
        }
    }

    private fun styleBanner(view: TextView) {
        val (color, message) = modeSummary(ReminderStore.load(this))
        view.text = message
        view.background = rounded(color)
    }

    private fun newBanner(): TextView = TextView(this).apply {
        textSize = 14f
        setTextColor(0xFFFFFFFF.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        styleBanner(this)
        banner = this
    }

    /** Saves a change to the reminder settings and brings the alarm and the banner up to date. */
    private fun updateReminder(change: (ReminderSettings) -> ReminderSettings) {
        val old = ReminderStore.load(this)
        val new = change(old)
        if (new == old) return
        ReminderStore.save(this, new)
        ReminderScheduler.arm(this)
        HeartbeatScheduler.arm(this)
        if (new.serverUrl != old.serverUrl) HeartbeatScheduler.sendIfStale(this, olderThanMs = 0L)
        banner?.let { styleBanner(it) }
        if (::reminderSummary.isInitialized) refreshReminderSummary()
    }

    private fun daySpinner(s: ReminderSettings): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Today's appointments", "Tomorrow's appointments"))
        setSelection(s.dayOffset.coerceIn(0, 1))
        onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateReminder { it.copy(dayOffset = position.coerceIn(0, 1)) }
            }
        }
    }

    private fun reminderSimSpinner(s: ReminderSettings): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, SimChoice.entries.map { it.label })
        setSelection(s.sim.ordinal)
        onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = SimChoice.entries.getOrElse(position) { SimChoice.DEFAULT }
                updateReminder { it.copy(sim = chosen) }
            }
        }
    }

    private fun reminderTimeButton(s: ReminderSettings): Button {
        val b = Button(this).apply { isAllCaps = false }
        fun label(minutes: Int) = "Reminder time: ${clock(minutes)} (tap to change)"
        b.text = label(s.minuteOfDay)
        b.setOnClickListener {
            pickMinutes(ReminderStore.load(this).minuteOfDay) { minutes ->
                updateReminder { it.copy(minuteOfDay = minutes) }
                b.text = label(minutes)
            }
        }
        return b
    }

    /** What the message looks like for a made-up customer tomorrow at 9:30. */
    private fun previewOf(template: String): String {
        val start = java.time.OffsetDateTime.now().plusDays(1).withHour(9).withMinute(30).withSecond(0).withNano(0)
        val sample = ApiAppointment(
            0, start.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME), "booked",
            "Eye test", "Dr Optic", "Jane Citizen", "0412 345 678"
        )
        return ReminderRules.render(template.ifBlank { ReminderRules.DEFAULT_TEMPLATE }, sample)
    }

    // SMS / notification permission, needed by reminders as much as by the manual send buttons.

    private lateinit var permStatus: TextView
    private lateinit var permButton: Button

    private fun missingPermissions(): List<String> {
        val missing = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return missing
    }

    private fun addPermissionRow(page: LinearLayout) {
        permStatus = text("", 12f)
        page.addView(permStatus)
        permButton = button("Allow SMS sending and notifications") {
            val missing = missingPermissions()
            if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_SMS)
        }
        page.addView(permButton)
        refreshPermissionRow()
    }

    private fun refreshPermissionRow() {
        if (!::permStatus.isInitialized) return
        val missing = missingPermissions()
        permStatus.text = if (missing.isEmpty()) "SMS sending and notifications: allowed."
        else "Not allowed yet: " + missing.joinToString { it.substringAfterLast('.') } + ". Reminders cannot be sent until SMS is allowed."
        permButton.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun addKeyControls(page: LinearLayout) {
        keyView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xFFEFEFEF.toInt())
            text = "Preparing key\u2026"
        }
        page.addView(keyView)
        page.addView(button("Copy public key") {
            executor.execute {
                val pem = try { GatewayKeys.publicKeyPem() } catch (e: Exception) { null }
                runOnUiThread { if (pem != null) { copyText(pem); toast("Public key copied") } else toast("Could not read the key") }
            }
        })
        page.addView(button("Make a new key\u2026") {
            AlertDialog.Builder(this)
                .setTitle("Make a new key?")
                .setMessage("The old key stops working immediately. You must register the new public key on the website before reminders work again.")
                .setPositiveButton("Make new key") { _, _ ->
                    executor.execute {
                        try {
                            GatewayKeys.regenerate()
                            GatewayLog.append(applicationContext, "Gateway key regenerated; register the new public key on the website")
                            HeartbeatScheduler.arm(applicationContext)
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

    private fun refreshReminderSummary() {
        if (!::reminderSummary.isInitialized) return
        val s = ReminderStore.load(this)
        val lines = ArrayList<String>()
        if (GatewayClient.endpointFor(s.serverUrl) == null) lines.add("Enter your website's https:// address on the Live screen.")
        val window = SendWindowStore.load(this)
        if (s.enabled && !SendWindow.isAllowed(window, ReminderScheduler.nextOccurrence(s.minuteOfDay, System.currentTimeMillis()))) {
            lines.add("Warning: ${clock(s.minuteOfDay)} is outside your safe sending times, so the automatic run will be ${window.behaviour.label.lowercase(Locale.getDefault())}.")
        }
        val last = ReminderStore.lastRun(this)
        lines.add(if (last.isNotBlank()) "Last run: $last" else "No reminder run yet.")
        reminderSummary.text = lines.joinToString("\n")
    }

    private fun confirmSendRemindersNow(fromTest: Boolean) {
        flushEdits?.invoke()
        val s = ReminderStore.load(this)
        if (fromTest && s.pilotMobile.isBlank()) {
            toast("Enter a pilot mobile first, so this cannot text everyone")
            return
        }
        val day = if (s.dayOffset == 0) "today" else "tomorrow"
        val who = if (s.pilotMobile.isBlank()) "EVERY customer with an appointment $day" else "the pilot mobile ${ContactBook.masked(s.pilotMobile)} only"
        val what = if (s.dryRun) "Dry run is on, so this only writes to the log." else "This sends real SMS messages to $who."
        AlertDialog.Builder(this)
            .setTitle("Send reminders now?")
            .setMessage("$what\nSafe sending times are ignored for this button. Anyone already reminded is skipped.")
            .setPositiveButton(if (s.dryRun) "Run" else "Send") { _, _ ->
                ReminderRunner.runAsync(this, ReminderTrigger.MANUAL_SEND) { runOnUiThread { refreshLogs(); refreshReminderSummary() } }
                toast("Working\u2026")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Look and feel ──

    private fun rounded(color: Int, radiusDp: Int = 12) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun LinearLayout.addSpaced(view: View, topDp: Int = 10) {
        addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(topDp)
        })
    }

    /** A section heading with a thin line above it. */
    private fun section(title: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14), 0, 0)
        addView(View(this@MainActivity).apply { setBackgroundColor(0xFFDDDDDD.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        addView(text(title, 17f, true))
    }

    private fun bigButton(title: String, subtitle: String, color: Int, action: () -> Unit) = Button(this).apply {
        val label = android.text.SpannableString("$title\n$subtitle").apply {
            setSpan(android.text.style.RelativeSizeSpan(1.5f), 0, title.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, title.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(0xFFFFFFFF.toInt())
        gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        background = rounded(color)
        minHeight = dp(96)
        setPadding(dp(18), dp(14), dp(18), dp(14))
        setOnClickListener { action() }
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
        page.addView(section("Safe sending times"))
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
        val schedules = ScheduleStore.all(this).filter { !it.isTest }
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
            refreshPermissionRow()
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                appendLog("Android granted SEND_SMS permission.")
                toast("SMS permission granted")
            } else {
                appendLog("Android denied SEND_SMS permission. Sending is unavailable; on Dev you can try Open SMS app, or check installation restrictions.")
                toast("SMS permission denied")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    companion object {
        private const val COLOR_LIVE = 0xFF2E7D32.toInt()
        private const val COLOR_SUMMARY = 0xFF1E6F8C.toInt()
        private const val COLOR_TEST = 0xFFEF6C00.toInt()
        private const val COLOR_DEV = 0xFF455A64.toInt()
        private const val TEST_SCHEDULE_ID = "schedule-test"
        private const val REQUEST_SMS = 4102
        private const val REQUEST_PHONE = 4103
        private const val REQUEST_SCHEDULE = 4104
    }
}

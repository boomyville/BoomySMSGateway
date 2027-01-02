# Boomy SMS Gateway — Android test app (v0.5.1)

This is the first, standalone Android diagnostic app for testing SMS sending from an Android phone. From v0.4 it can read appointments from the Boomy Appointments website and text reminders (see *Appointment reminders* below). It does not report results back to the website yet.

## Screens

The app opens on a home screen with a banner and four buttons. The banner is **green LIVE** when reminders really go to every customer, **orange TEST MODE** when a dry run or a pilot mobile is active, and **grey OFF** when automatic sending is off.

- **Live**: the real thing. Turn on daily reminders (turning on live mode asks you to confirm), choose today's or tomorrow's appointments, the time, the SIM and the message (with a preview for a sample customer). Also safe sending times, the connection to the website (address and this phone's public key) and the reliability settings. If reminders are still in test mode there is a **Go live** button that turns off the dry run and clears the pilot mobile after a confirmation.
- **Daily summary**: one text a day to a staff mobile listing the day's appointments (times and first names only). See *Daily summary* below.
- **Test**: pilot mobile, dry run switch, *Check appointments now (dry run)*, *Send to the pilot mobile now* (refuses to run without a pilot mobile, so it can never text everyone) and *Forget which appointments were already reminded*.
- **Dev**: the original diagnostics: manual SMS (direct, multipart, open SMS app), saved contacts, SIM choice, scheduled messages, internet test and the log.

The Live and Test screens both show an SMS-permission row if Android has not yet allowed SMS or notifications. The back button returns to the home screen, and rotating the phone keeps you on the same screen.

## What is included

- Enter a recipient number and optional nickname.
- Save nicknames and numbers in a small, private, on-device address book.
- Select a saved contact.
- Choose a sample template or write a custom message.
- **Dual SIM:** if the phone has two active SIMs, choose whether to send from SIM 1, SIM 2, the last used SIM or the default SIM. The choice only appears on dual-SIM phones and needs the Phone permission (the app asks via a button). SIM 1 / SIM 2 never fall back to the other SIM: if the chosen SIM is unavailable the send fails and is logged.
- **Scheduled messages:** pick a saved contact, write or choose a template (`{name}` is replaced with the contact's nickname), choose once / hourly / daily / weekly and a first-send time. Each send creates a notification and a log entry. Schedules can be paused, resumed, sent immediately or deleted, and are re-armed after a reboot.
- **Safe sending times:** automated messages are only sent inside an allowed window. The default is 09:00 to 17:00 (business hours) on every day, in the phone's time zone. You can change the hours, untick days, or switch the whole thing off. A dropdown chooses what happens when a send comes due outside the window: **Abort the send** (default) or **Retry at the next allowed time**. Aborted and held sends create a notification and a log entry. With *Retry*, a schedule keeps at most one held send, so an hourly schedule blocked overnight sends once at the next allowed time rather than as a burst, and a held send never shifts the schedule's normal timetable. The manual test buttons and *Send now* ignore these rules. Overnight windows (e.g. 20:00 to 06:00) work, and the weekday checked is the weekday of the moment of sending.
- **Appointment reminders:** reads the day's appointments from the website's `gateway_api.php` and texts each customer. See below.
- Test three sending paths:
  1. **Direct SMS** — uses Android `SmsManager` (requires SMS permission).
  2. **Long/multipart SMS** — splits longer text into SMS segments.
  3. **Open SMS app** — opens the phone's messaging app with the recipient and message filled in; you press Send yourself.
- HTTPS connectivity test against Google's `generate_204` endpoint, including HTTP status and elapsed time.
- Copyable equivalent curl command.
- On-device diagnostic log with copy/clear controls. Phone numbers are masked in logs and message bodies are not logged.

## Reschedule test (Dev screen)

Checks whether Android delays or blocks a repeating alarm chain, which is how scheduled messages are sent.

1. Open **Dev > Reschedule test**. Enter a mobile number and a message. `{n}` becomes the run number and `{time}` the time the run was due.
2. Pick a start time, an interval (5 min to 2 h) and repeats: once, a set number of times, or ongoing (stops after 500 runs or when you press Stop).
3. Press **Start test**. Each run sends a real SMS and records when it was due, when it fired, how late it was, any skipped slots, whether the phone was in Doze and its app standby bucket.
4. **Copy report** gives a summary you can paste. Safe sending times do not apply to the test.

Notes: in Doze, Android allows roughly one exact alarm per 9 minutes per app, so 5 minute intervals may show lateness. That is the behaviour the test is meant to expose. Use a number you own, because it sends real texts.

## Appointment reminders

1. **Register this phone on the website.** Open the app, scroll to *Appointment reminders (website)*, tap **Copy public key**, then paste it into the website under **Settings > SMS gateway > add device**. The key pair is created inside Android's secure Keystore the first time the app needs it. The private key cannot be read, copied or backed up, not even by this app, so there is no key file to look after. If the phone is lost or replaced, disable it on the website and register the new phone's key.
2. **Enter the website address**, e.g. `https://your-site.example.com`. It must be `https://` (Android blocks plain http). The app adds `/gateway_api.php` unless you typed the full address.
3. **Pick the day, time and message.** Choose today's or tomorrow's appointments and the time of day to run. Message tokens: `{name}` (first name), `{fullname}`, `{date}`, `{time}`, `{type}`, `{provider}`. Dates and times are shown in the practice's time zone, whatever time zone the phone is in.
4. **Test with one customer first.** Put a mobile in *Pilot mobile*. Only that customer's appointments are requested, and the phone checks again that each number matches, so nobody else can be texted even if the website ignores the filter. Leave it empty to remind everyone.
5. **Dry run is on by default.** Tap *Check appointments now (dry run)*: the log shows who would be texted and the exact message, and nothing is sent. Untick *Dry run* when you are happy, then use *Send reminders now* or tick *Send reminders automatically every day*.

Notes:
- Automatic runs obey **Safe sending times** (abort, or retry at the next allowed time). The default window is 09:00 to 17:00 and the default reminder time is 09:30. The app warns if the reminder time is outside the window. The two manual buttons ignore the window.
- Each appointment is reminded **once**. The app remembers which ones (for 60 days), so retries and repeated button presses never text anyone twice. If an appointment is moved, it is treated as a new one. *Forget which appointments were already reminded* clears the list, which is handy when testing with the pilot number.
- If the website cannot be reached at the usual time the app tries again up to three times, 15 minutes apart. Reminders are only for the statuses booked, unconfirmed and confirmed. A single run sends at most 100 messages.
- If the phone's clock is wrong, the website's reply includes its own time and the app corrects itself and retries once.
- The log masks numbers. **Dry runs are the one exception** to "no message bodies in the log": they print the message text so you can check it.
- **Results go back to the website.** Every few minutes (you choose 1 to 60, default 5) the phone sends a heartbeat (permissions, battery settings, last run, how many results are waiting), and after each reminder it reports *sent*, *delivered* or *failed*. The website shows ✉️ / ✅ / ⚠️ on the calendar appointment and a health status under Settings > SMS gateway. Nothing with a name, number or message text is sent. Reports that cannot be delivered (no signal, website down) wait on the phone, survive a reboot, and go out when it can reach the site. Switch it off, or send now, under *Status reports to the website* on the Live screen. The website must allow it for this phone (on for newly added devices; otherwise press *Allow status reports* there).
- **The website can ask the phone to act, and shows its log.** Under Settings > SMS gateway > *Phone actions* an admin can press *Run reminders now* or *Run daily summary now*. The phone finds out in the reply to its next heartbeat (so with a 5 minute interval it is within 5 minutes; a shorter interval reacts sooner but uses more battery and data). It tells the website it has taken the job (only one phone can), runs it with its **own saved settings**, so dry run, the template and Safe sending times all still apply (outside the allowed times it does nothing and says so; a summary already sent today is not sent twice), and reports done or failed. The website never supplies message text or numbers. The phone also uploads its diagnostics log with phone numbers masked and dry-run message previews removed (untick *Upload phone log* to stop that). It appears on the website's Logs page under *Phone*. Set the interval and see the last request under *Status reports to the website* on the Live screen.
- ✅ needs the carrier to send delivery receipts. If yours does not, reminders stay at ✉️, which still means Android handed the text to the network.
- If Android reports a send failed (no service, radio off, ...), the reminder is forgotten from the "already reminded" list so the next run tries it again. A failed *delivery* is not retried automatically, because the text may well have arrived.

## Daily summary

A second, separate feature: once a day the phone texts **one staff mobile** a list of that day's appointments, for example:

```
Appointments Tue 5 Jan (3):
9:30am Jane
12:05pm Tom
2:00pm Mei
```

Only the time and the **first name** are included. Surnames, numbers, appointment types and notes are never put in the text. Open **Daily summary** on the home screen.

1. Enter the staff mobile. Pick today's or tomorrow's appointments and the time (10:00 by default).
2. **Dry run is on by default.** Tap *Preview today's summary* to see exactly what would be sent (nothing is sent), then untick *Dry run* and tick *Send the summary automatically every day*.
3. *Send summary now* sends straight away, ignoring Safe sending times. It asks first.

Notes:
- It uses the website connection, SIM and permissions set up for appointment reminders (Live screen).
- Automatic runs obey **Safe sending times** and send each day **at most once**, so a retry or a second alarm never sends it twice. If the website cannot be reached, it tries again up to three times, 15 minutes apart. If the phone is off at the chosen time, that day is skipped, not sent late.
- A day with no appointments still sends "none booked", so you know it ran.
- More than 60 appointments are cut off with "+N more not listed".
- Notifications and the normal log only say whether it was sent. In dry-run mode the log does contain the text (first names and times) so you can check it.

## Build an APK with GitHub Actions

1. Download and extract this ZIP.
2. In your GitHub repository, upload the **contents** of the extracted folder to the repository root (not the enclosing `boomy-sms-gateway-bundle` folder).
   - The upload must include both `.github/workflows/build-android-sms-gateway.yml` and `android-sms-gateway/`.
   - GitHub's web upload UI may not preserve hidden `.github` folders on every mobile browser. If it does not, create/upload the workflow file separately at `.github/workflows/build-android-sms-gateway.yml`.
3. Commit the files to your `feature` branch.
4. Open the repository's **Actions** tab and select **Build Android SMS Gateway APK**.
5. Choose **Run workflow** on the `feature` branch.
6. When the run completes, open it and download the `boomy-sms-gateway-apk` artifact.
7. Extract the artifact ZIP on your Android phone. Install `app-release.apk`.

The workflow also runs automatically when files under `android-sms-gateway/` or the workflow itself are pushed.

## Signing (so updates keep your data)

Android only installs an update over an existing app if both are signed with the **same key**. Debug builds get a new random key each CI run, which is why updates forced an uninstall. Builds are now signed with your own key, stored in GitHub secrets.

One-time setup, on your computer (needs Java's `keytool`):

```
keytool -genkeypair -v -keystore boomy-release.jks -alias boomy -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 boomy-release.jks     # macOS: base64 -i boomy-release.jks
```

In the repo go to Settings > Secrets and variables > Actions and add:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_B64` | the base64 output |
| `ANDROID_KEYSTORE_PASSWORD` | the keystore password you chose |
| `ANDROID_KEY_ALIAS` | `boomy` |
| `ANDROID_KEY_PASSWORD` | the key password (same as the keystore password if you pressed Enter) |

Keep `boomy-release.jks` and its passwords in a password manager **and never commit them**. If you lose the key, the next update needs an uninstall again. Bump `versionCode` in `app/build.gradle.kts` for every build you want to install as an update.

Moving from an old debug build to the first signed build needs one last uninstall, because the key changes once.

## App icon

The launcher icon is an adaptive icon (`res/mipmap-anydpi-v26`, `res/drawable/ic_launcher_foreground.xml`, colour in `res/values/colors.xml`). Change the colour or the drawing there.

## Android installation and SMS permission notes

- This is a sideloaded debug APK. Android may ask you to allow installation from the browser or file manager you used.
- Direct SMS needs the `SEND_SMS` permission. Android treats this as a restricted permission on some installation paths/devices. If Android refuses to grant it, do not assume toggling Developer Options will fix it; we will inspect the exact error and use ADB or another installation route if needed.
- The app's **Open SMS app** method does not require the app to hold `SEND_SMS`; you send manually in your normal messaging app.
- Test with your own phone number first. Your carrier may charge for SMS or apply fair-use limits.
- A successful "SMS sent" callback means Android/carrier accepted the send request; it does not guarantee the recipient received it. Delivery receipts are requested only for appointment reminders (see Appointment reminders).

## Current scope / privacy

- The app stores your website address, reminder settings, and a list of appointment IDs already reminded. It does not store the customer list or appointment details; they are fetched when a reminder run happens and used in memory. The signing key lives in the Android Keystore.
- Saved contacts and diagnostic logs remain in this app's private local storage.
- Logs mask phone numbers and do not include message bodies.
- **Making scheduled sends reliable.** Android defers background alarms for apps it considers idle, which on some phones delays sends by hours overnight. The **Reliable scheduling** section shows three settings and buttons to fix them: allow exact alarms, set battery to unrestricted, and allow notifications. On Samsung phones also check Settings > Battery > Background usage limits and keep the app out of Sleeping apps / Deep sleeping apps. When a send fires more than two minutes after it was due, the log says how late it was.
- Scheduled sends run from Android alarms. If the phone is off at the scheduled time the run is skipped, not sent late. Without the "alarms & reminders" permission Android may deliver sends a few minutes late.
- Contacts without a nickname cannot be used with `{name}` templates, so the app never sends a masked number as a name.
- Not built yet: reading reply messages, and the website-triggered OTP push.

## Project layout

```text
.github/workflows/build-android-sms-gateway.yml
android-sms-gateway/
  settings.gradle.kts
  build.gradle.kts
  gradle.properties
  app/build.gradle.kts
  app/src/main/AndroidManifest.xml
  app/src/main/java/au/com/boomy/smsgateway/MainActivity.kt   (Home / Live / Test / Dev screens)
  app/src/main/java/au/com/boomy/smsgateway/SmsStatusReceiver.kt
  app/src/main/java/au/com/boomy/smsgateway/SmsSender.kt      (SIM selection + sending, UI-free)
  app/src/main/java/au/com/boomy/smsgateway/Schedule.kt       (schedules, alarms, notifications, boot receiver)
  app/src/main/java/au/com/boomy/smsgateway/SendWindow.kt     (safe sending times rules, no Android dependencies)
  app/src/main/java/au/com/boomy/smsgateway/SendWindowStore.kt (saves the safe sending times settings)
  app/src/main/java/au/com/boomy/smsgateway/GatewayJwt.kt     (builds the signed token for the website API, no Android dependencies)
  app/src/main/java/au/com/boomy/smsgateway/GatewayKeys.kt    (this phone's Keystore key pair and signing)
  app/src/main/java/au/com/boomy/smsgateway/GatewayClient.kt  (calls gateway_api.php over https)
  app/src/main/java/au/com/boomy/smsgateway/ReminderRules.kt  (who gets a reminder, message text, pilot filter; no Android dependencies)
  app/src/main/java/au/com/boomy/smsgateway/ReminderStore.kt  (reminder settings and the already-reminded list)
  app/src/main/java/au/com/boomy/smsgateway/Reminders.kt      (daily alarm, retries, the reminder run, alarm receiver)
  app/src/main/java/au/com/boomy/smsgateway/Reliability.kt    (exact alarm / battery / notification status + settings links)
  app/src/main/java/au/com/boomy/smsgateway/ContactBook.kt    (contact lookup, {name} templates)
  app/src/main/java/au/com/boomy/smsgateway/GatewayLog.kt     (shared log)
```

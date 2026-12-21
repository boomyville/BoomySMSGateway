# Boomy SMS Gateway — Android test app (v0.3)

This is the first, standalone Android diagnostic app for testing SMS sending from an Android phone. It is **not connected to the Boomy Appointments server yet** and does not send appointment reminders automatically.

## What is included

- Enter a recipient number and optional nickname.
- Save nicknames and numbers in a small, private, on-device address book.
- Select a saved contact.
- Choose a sample template or write a custom message.
- **Dual SIM:** if the phone has two active SIMs, choose whether to send from SIM 1, SIM 2, the last used SIM or the default SIM. The choice only appears on dual-SIM phones and needs the Phone permission (the app asks via a button). SIM 1 / SIM 2 never fall back to the other SIM: if the chosen SIM is unavailable the send fails and is logged.
- **Scheduled messages:** pick a saved contact, write or choose a template (`{name}` is replaced with the contact's nickname), choose once / hourly / daily / weekly and a first-send time. Each send creates a notification and a log entry. Schedules can be paused, resumed, sent immediately or deleted, and are re-armed after a reboot.
- **Safe sending times:** automated messages are only sent inside an allowed window. The default is 09:00 to 17:00 (business hours) on every day, in the phone's time zone. You can change the hours, untick days, or switch the whole thing off. A dropdown chooses what happens when a send comes due outside the window: **Abort the send** (default) or **Retry at the next allowed time**. Aborted and held sends create a notification and a log entry. With *Retry*, a schedule keeps at most one held send, so an hourly schedule blocked overnight sends once at the next allowed time rather than as a burst, and a held send never shifts the schedule's normal timetable. The manual test buttons and *Send now* ignore these rules. Overnight windows (e.g. 20:00 to 06:00) work, and the weekday checked is the weekday of the moment of sending.
- Test three sending paths:
  1. **Direct SMS** — uses Android `SmsManager` (requires SMS permission).
  2. **Long/multipart SMS** — splits longer text into SMS segments.
  3. **Open SMS app** — opens the phone's messaging app with the recipient and message filled in; you press Send yourself.
- HTTPS connectivity test against Google's `generate_204` endpoint, including HTTP status and elapsed time.
- Copyable equivalent curl command.
- On-device diagnostic log with copy/clear controls. Phone numbers are masked in logs and message bodies are not logged.

## Build an APK with GitHub Actions

1. Download and extract this ZIP.
2. In your GitHub repository, upload the **contents** of the extracted folder to the repository root (not the enclosing `boomy-sms-gateway-bundle` folder).
   - The upload must include both `.github/workflows/build-android-sms-gateway.yml` and `android-sms-gateway/`.
   - GitHub's web upload UI may not preserve hidden `.github` folders on every mobile browser. If it does not, create/upload the workflow file separately at `.github/workflows/build-android-sms-gateway.yml`.
3. Commit the files to your `feature` branch.
4. Open the repository's **Actions** tab and select **Build Android SMS Gateway APK**.
5. Choose **Run workflow** on the `feature` branch.
6. When the run completes, open it and download the `boomy-sms-gateway-debug-apk` artifact.
7. Extract the artifact ZIP on your Android phone. Install `app-debug.apk`.

The workflow also runs automatically when files under `android-sms-gateway/` or the workflow itself are pushed.

## Android installation and SMS permission notes

- This is a sideloaded debug APK. Android may ask you to allow installation from the browser or file manager you used.
- Direct SMS needs the `SEND_SMS` permission. Android treats this as a restricted permission on some installation paths/devices. If Android refuses to grant it, do not assume toggling Developer Options will fix it; we will inspect the exact error and use ADB or another installation route if needed.
- The app's **Open SMS app** method does not require the app to hold `SEND_SMS`; you send manually in your normal messaging app.
- Test with your own phone number first. Your carrier may charge for SMS or apply fair-use limits.
- A successful "SMS sent" callback means Android/carrier accepted the send request; it does not guarantee the recipient received it. Delivery reports are not requested in this initial test build.

## Current scope / privacy

- No server URL, API key, customer list, or appointment data is included.
- Saved contacts and diagnostic logs remain in this app's private local storage.
- Logs mask phone numbers and do not include message bodies.
- **Making scheduled sends reliable.** Android defers background alarms for apps it considers idle, which on some phones delays sends by hours overnight. The **Reliable scheduling** section shows three settings and buttons to fix them: allow exact alarms, set battery to unrestricted, and allow notifications. On Samsung phones also check Settings > Battery > Background usage limits and keep the app out of Sleeping apps / Deep sleeping apps. When a send fires more than two minutes after it was due, the log says how late it was.
- Scheduled sends run from Android alarms. If the phone is off at the scheduled time the run is skipped, not sent late. Without the "alarms & reminders" permission Android may deliver sends a few minutes late.
- Contacts without a nickname cannot be used with `{name}` templates, so the app never sends a masked number as a name.
- This build has no server integration yet: no appointment API reading and no remote (PHP/OTP) trigger.

## Project layout

```text
.github/workflows/build-android-sms-gateway.yml
android-sms-gateway/
  settings.gradle.kts
  build.gradle.kts
  gradle.properties
  app/build.gradle.kts
  app/src/main/AndroidManifest.xml
  app/src/main/java/au/com/boomy/smsgateway/MainActivity.kt
  app/src/main/java/au/com/boomy/smsgateway/SmsStatusReceiver.kt
  app/src/main/java/au/com/boomy/smsgateway/SmsSender.kt      (SIM selection + sending, UI-free)
  app/src/main/java/au/com/boomy/smsgateway/Schedule.kt       (schedules, alarms, notifications, boot receiver)
  app/src/main/java/au/com/boomy/smsgateway/SendWindow.kt     (safe sending times rules, no Android dependencies)
  app/src/main/java/au/com/boomy/smsgateway/SendWindowStore.kt (saves the safe sending times settings)
  app/src/main/java/au/com/boomy/smsgateway/Reliability.kt    (exact alarm / battery / notification status + settings links)
  app/src/main/java/au/com/boomy/smsgateway/ContactBook.kt    (contact lookup, {name} templates)
  app/src/main/java/au/com/boomy/smsgateway/GatewayLog.kt     (shared log)
```

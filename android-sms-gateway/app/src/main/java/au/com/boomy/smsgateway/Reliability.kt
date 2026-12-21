package au.com.boomy.smsgateway

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Android defers or drops background alarms unless the user opts the app out of battery limits.
 * These helpers report the three settings that decide whether scheduled sends fire on time, and
 * build the system-settings screens where the user can change them.
 */
object Reliability {
    /** Exact alarms fire on time, even in Doze. Without them Android may delay sends by hours. */
    fun exactAlarmsAllowed(context: Context): Boolean = Scheduler.canScheduleExact(context)

    fun batteryUnrestricted(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

    private fun packageUri(context: Context) = Uri.parse("package:${context.packageName}")

    fun exactAlarmSettings(context: Context): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri(context))
        } else {
            null
        }

    fun batterySettings(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(context))

    fun notificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}

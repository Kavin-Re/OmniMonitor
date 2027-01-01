package com.omnimonitor.sentinel

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.resilience.OemCompatibilityRegistry

/** What is missing for full checks. Each step stands alone, so a refused one stays visible. */
enum class SetupStep(val text: String, val button: String, val optional: Boolean = false) {
    SENSORS("Phone and Location: lets ATIS see 2G downgrades, GPS spoofing and active calls.", "Grant Phone & Location"),
    ALERTS("Alerts: ATIS may not show notifications, so the watchdog finds problems without telling you.", "Allow alerts"),
    USAGE("Usage Access: lets ATIS know which app you had open when the microphone or camera turned on.", "Grant Usage Access"),
    WATCHDOG("24/7 Watchdog: catches microphone and camera use while the screen is off.", "Turn On 24/7 Watchdog"),
    BATTERY("Battery: Android may stop the watchdog to save power.", "Allow in background"),
    AUTOSTART("Autostart: this phone's maker stops apps that are not on its own list.", "Open autostart list", optional = true),
    BACKGROUND_LOCATION(
        "Location \"Allow all the time\": without it, GPS checks wait after each restart until you open ATIS. Locations stay on this phone.",
        "Allow all the time", optional = true
    );

    companion object {
        fun missing(
            sensors: Boolean,
            alerts: Boolean,
            usage: Boolean,
            watchdog: Boolean,
            battery: Boolean,
            autostart: Boolean,
            location: Boolean,
            backgroundLocation: Boolean
        ): List<SetupStep> = buildList {
            if (!sensors) add(SENSORS)
            if (!alerts) add(ALERTS)
            if (!usage) add(USAGE)
            if (!watchdog) add(WATCHDOG)
            if (watchdog && !battery) add(BATTERY)
            if (watchdog && !autostart) add(AUTOSTART)
            if (watchdog && location && !backgroundLocation) add(BACKGROUND_LOCATION)
        }

        fun missing(context: Context, watchdog: Boolean): List<SetupStep> {
            val caps = PermissionChecker.inspect(context)
            return missing(
                sensors = caps.hasPhoneState && caps.hasLocation,
                alerts = SentinelAlerts.canShow(context),
                usage = caps.hasUsageStats,
                watchdog = watchdog,
                battery = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
                autostart = !OemCompatibilityRegistry.evaluate().needsAutostartSetting || prefs(context).getBoolean(KEY_AUTOSTART_OPENED, false),
                location = caps.hasLocation,
                backgroundLocation = hasBackgroundLocation(context)
            )
        }

        fun hasBackgroundLocation(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        @SuppressLint("BatteryLife") // Not for the Play Store, and the watchdog is made to run around the clock.
        fun batteryRequest(context: Context) =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))

        fun openAlertSettings(context: Context) {
            val page = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            runCatching { context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }

        /** Android cannot tell whether the maker's own list was changed, so a visit counts as done. */
        fun openAutostart(context: Context) {
            if (OemCompatibilityRegistry.openOemAutostartOrBatterySettings(context)) {
                prefs(context).edit().putBoolean(KEY_AUTOSTART_OPENED, true).apply()
            }
        }

        private const val KEY_AUTOSTART_OPENED = "autostart_opened"
        private fun prefs(context: Context) = context.getSharedPreferences("omnisentinel_setup", Context.MODE_PRIVATE)
    }
}

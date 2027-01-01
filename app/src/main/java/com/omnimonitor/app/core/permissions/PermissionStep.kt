package com.omnimonitor.app.core.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.notifications.NotificationAccess

/** What the user can allow, and what that opens. The diagnostics page lists what the phone can do, which is something else. */
enum class PermissionStep(val title: String, val unlocks: String) {
    USAGE("Usage Access", "Screen time, data per app, the billing cycle and the timeline."),
    NOTIFICATIONS("Notifications", "Warnings about data, battery and the hotspot, and the live monitor."),
    LOCATION("Location", "Satellites and position, the name and signal of the Wi-Fi, and cell details."),
    PHONE("Phone", "Mobile network type, signal and cell identity. No calls and no numbers are read."),
    NOTIFICATION_ACCESS("Notification Access", "The history of notifications and what made you unlock the phone."),
    BATTERY("Unrestricted Battery", "Measuring goes on while the phone is idle, so curves have no gaps."),
    OVERLAY("Display Over Other Apps", "The floating view with speed and battery.");

    fun isGranted(context: Context): Boolean = when (this) {
        USAGE -> PermissionChecker.hasUsageStatsPermission(context)
        NOTIFICATIONS -> NotificationAccess.isOn(context)
        NOTIFICATION_ACCESS -> PermissionChecker.isNotificationServiceEnabled(context)
        BATTERY -> context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
        OVERLAY -> Settings.canDrawOverlays(context)
        LOCATION, PHONE -> context.checkSelfPermission(permissions.first()) == PackageManager.PERMISSION_GRANTED
    }

    /** What Android can ask for with its own dialog. */
    val permissions: List<String>
        get() = when (this) {
            NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
            LOCATION -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            PHONE -> listOf(Manifest.permission.READ_PHONE_STATE)
            else -> emptyList()
        }

    /** The page with the switch. Also the way out when Android no longer shows its dialog. */
    @SuppressLint("BatteryLife") // Not for the Play Store, and the app is made for measuring around the clock.
    fun settingsIntent(context: Context): Intent {
        val app = Uri.fromParts("package", context.packageName, null)
        return when (this) {
            USAGE -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            NOTIFICATIONS -> NotificationAccess.settingsIntent(context)
            NOTIFICATION_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
            OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, app)
            LOCATION, PHONE -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

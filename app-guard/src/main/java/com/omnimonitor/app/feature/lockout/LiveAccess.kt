package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.notifications.NotificationAccess
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import com.omnimonitor.app.core.PermissionChecker

/** What OmniGuard may do right now, read together so that the setup checks never contradict each other. */
data class LiveAccess(
    val usage: Boolean,
    val watcher: Boolean,
    val overlay: Boolean,
    val unrestrictedBattery: Boolean,
    val notifications: Boolean,
    val deviceAdmin: Boolean,
    val deviceOwner: Boolean,
    /** True too on a tablet that cannot be called. */
    val phoneCalls: Boolean = true,
    val installPackages: Boolean = true
) {
    companion object {
        const val RECHECK_MS = 2_000L

        fun read(context: Context) = LiveAccess(
            usage = PermissionChecker.hasUsageStatsPermission(context),
            watcher = UrlBarGamingWatcher.isWorking(context),
            overlay = Settings.canDrawOverlays(context),
            unrestrictedBattery = context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) ?: true,
            notifications = NotificationAccess.isOn(context),
            deviceAdmin = SelfProtection.isAdminActive(context),
            deviceOwner = DeviceOwnerEnforcer.isDeviceOwner(context),
            phoneCalls = !context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY) ||
                context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
            installPackages = context.packageManager.canRequestPackageInstalls()
        )
    }
}

/** Android's own question, in which one tap is enough. */
object BatteryRequest {
    @android.annotation.SuppressLint("BatteryLife") // OmniGuard is not in a store, and without it the limits stop.
    fun intent(context: Context): android.content.Intent = android.content.Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${context.packageName}")
    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
}

package com.omnimonitor.app.feature.lockout

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.UserManager

data class ProtectionHealthStatus(
    val coverageLimitedProfileOnly: Boolean,
    val coverageNote: String?,
    val protectionDegraded: Boolean,
    val degradedReasons: List<String>,
    val deviceAdminActive: Boolean,
    val deviceOwnerActive: Boolean,
    val deviceAdminLabel: String,
    val postNotificationsGranted: Boolean = true
)

object ProtectionHealthMonitor {
    private const val RECENT_EXIT_MS = 24 * 60 * 60_000L

    fun evaluate(
        context: Context,
        usageAccessGranted: Boolean,
        accessibilityWatcherEnabled: Boolean,
        accessibilityExpected: Boolean,
        heartbeatAgeMs: Long,
        maxHeartbeatAgeMs: Long = 120_000L
    ): ProtectionHealthStatus {
        val degraded = mutableListOf<String>()
        if (!usageAccessGranted) {
            degraded += "USAGE_ACCESS_REVOKED"
        }
        if (accessibilityExpected && !accessibilityWatcherEnabled) {
            degraded += "ACCESSIBILITY_SERVICE_STOPPED"
        }
        if (heartbeatAgeMs > maxHeartbeatAgeMs) {
            degraded += "MONITOR_HEARTBEAT_STALE"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val recentExit = am?.getHistoricalProcessExitReasons(context.packageName, 0, 1)?.firstOrNull()
                    ?.takeIf { System.currentTimeMillis() - it.timestamp < RECENT_EXIT_MS }
                when (recentExit?.reason) {
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> degraded += "RECENT_LMK_KILL"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> degraded += "RECENT_FORCE_STOP"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> degraded += "RECENT_USER_STOPPED"
                    android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> degraded += "RECENT_PERMISSION_REVOKED"
                    android.app.ApplicationExitInfo.REASON_CRASH,
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE,
                    android.app.ApplicationExitInfo.REASON_ANR -> degraded += "RECENT_CRASH_OR_ANR"
                }
                if (am?.isBackgroundRestricted == true) {
                    degraded += "BACKGROUND_RESTRICTED"
                }
            }
        }
        val isAdmin = SelfProtection.isAdminActive(context)
        val isOwner = DeviceOwnerEnforcer.isDeviceOwner(context)
        if (SelfProtection.isEnabled(context)) {
            if (!isAdmin) degraded += "DEVICE_ADMIN_INACTIVE"
            if (isOwner && !DeviceOwnerEnforcer.isHardened(context)) degraded += "UNINSTALL_NOT_BLOCKED"
        }
        // A computer can remove the app from any phone that has no Device Owner.
        val debuggingMatters = ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED ||
            SelfProtection.isEnabled(context) && !isOwner
        if (debuggingMatters && DeviceOwnerPreflight.isUsbDebuggingOn(context)) degraded += "ADB_DEBUGGING_ENABLED"

        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        val userCount = runCatching { um?.userProfiles?.size ?: 1 }.getOrDefault(1)
        val coverageLimited = userCount > 1
        val notifGranted = if (Build.VERSION.SDK_INT >= 33) {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true
        if (!notifGranted) {
            degraded += "NOTIFICATIONS_DISABLED"
        }

        return ProtectionHealthStatus(
            coverageLimitedProfileOnly = coverageLimited,
            coverageNote = if (coverageLimited) {
                "COVERAGE_LIMITED: This profile only (OEM App Clones / Work Profile / Secure Folder run in separate user profiles)."
            } else null,
            protectionDegraded = degraded.isNotEmpty(),
            degradedReasons = degraded,
            deviceAdminActive = isAdmin,
            deviceOwnerActive = isOwner,
            deviceAdminLabel = "Device admin blocks uninstalling and force stop. Protection keeps its off switch behind the PIN.",
            postNotificationsGranted = notifGranted
        )
    }
}

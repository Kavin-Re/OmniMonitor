package com.omniguard.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.feature.lockout.DeviceOwnerEnforcer

/** Starts the monitor from the background, and says so when Android does not allow it. */
object GuardServiceStarter {
    private const val STOPPED_NOTIFICATION_ID = 9422

    /** True when the monitor runs or its start was accepted. */
    fun ensureRunning(context: Context): Boolean {
        if (GuardMonitorService.isRunning.value) return true
        val started = mayStartInBackground(context) && runCatching {
            context.startForegroundService(Intent(context, GuardMonitorService::class.java))
        }.isSuccess
        if (!started) reportStopped(context)
        return started
    }

    private fun mayStartInBackground(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return DeviceOwnerEnforcer.isDeviceOwner(context) ||
            power?.isIgnoringBatteryOptimizations(context.packageName) == true ||
            // From Android 15 the overlay permission only counts while an overlay is on screen.
            (Build.VERSION.SDK_INT < 35 && Settings.canDrawOverlays(context))
    }

    fun reportStopped(context: Context) {
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P1_ACTION_REQUIRED,
            notificationId = STOPPED_NOTIFICATION_ID,
            dedupKey = "guard_stopped",
            title = "OmniGuard protection stopped",
            body = "Android did not allow it to restart. Tap to resume, and allow unrestricted battery use to prevent this.",
            targetRoute = "lockout"
        )
    }

    fun clearStoppedNotice(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(STOPPED_NOTIFICATION_ID) }
    }
}

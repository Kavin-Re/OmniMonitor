package com.omnimonitor.app.core.monitoring

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter

/**
 * Starts and stops Live Monitor and the overlay, and remembers what the user chose. After a restart of the phone, an
 * update or a moment in which Android refused to start them, they come back from here.
 */
object LiveMonitorControl {
    private const val PREFS = "omni_live_monitor"
    private const val KEY_LIVE = "live_monitor_wanted"
    private const val KEY_HUD = "hud_wanted"
    private const val PAUSED_NOTIF_ID = 4205

    fun isWanted(context: Context): Boolean = prefs(context).getBoolean(KEY_LIVE, false)

    fun isHudWanted(context: Context): Boolean = prefs(context).getBoolean(KEY_HUD, false)

    /** Chosen by the user, but Android did not let it run. */
    fun isPaused(context: Context): Boolean = isWanted(context) && !LiveMonitorService.isRunning.value

    /** Null when it starts, otherwise why Android refused. Then a notification offers to resume it. */
    fun start(context: Context): String? {
        prefs(context).edit().putBoolean(KEY_LIVE, true).apply()
        return launch(context, LiveMonitorService::class.java)
    }

    fun stop(context: Context) {
        prefs(context).edit().putBoolean(KEY_LIVE, false).apply()
        context.stopService(Intent(context, LiveMonitorService::class.java))
        clearPausedNotice(context)
    }

    /** False when the overlay permission is missing. */
    fun startHud(context: Context): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        prefs(context).edit().putBoolean(KEY_HUD, true).apply()
        return launch(context, FloatingHudService::class.java) == null
    }

    fun stopHud(context: Context) {
        prefs(context).edit().putBoolean(KEY_HUD, false).apply()
        context.stopService(Intent(context, FloatingHudService::class.java))
    }

    /** Brings back what the user had on. Called after a restart or an update, and when the app opens. */
    fun resume(context: Context) {
        if (isPaused(context)) launch(context, LiveMonitorService::class.java)
        if (isHudWanted(context) && !FloatingHudService.isRunning.value && Settings.canDrawOverlays(context)) {
            launch(context, FloatingHudService::class.java)
        }
    }

    private fun launch(context: Context, service: Class<out Service>): String? = runCatching {
        context.startForegroundService(Intent(context, service))
    }.exceptionOrNull()?.let {
        reportPaused(context, it)
        it.javaClass.simpleName
    }

    /**
     * Android can also refuse at this point, for example when it restarts a stopped service by itself. An exception
     * here would count as a crash, and two of them switch on Safe Mode.
     */
    internal fun enterForeground(service: Service, id: Int, notification: android.app.Notification): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        return try {
            foreground(service, id, notification, type)
            clearPausedNotice(service)
            true
        } catch (e: Exception) {
            reportPaused(service, e)
            false
        }
    }

    @androidx.annotation.VisibleForTesting
    internal var foreground: (Service, Int, android.app.Notification, Int) -> Unit = ServiceCompat::startForeground

    private fun reportPaused(context: Context, cause: Throwable) {
        Log.w("LiveMonitorControl", "Android refused the start", cause)
        OmniNotificationRouter.post(
            context = context,
            tier = NotificationTier.P2_HEADS_UP,
            dedupKey = "live_monitor_paused",
            title = "Live Monitor is paused",
            body = "Android did not let it start in the background. Tap to resume.",
            targetRoute = "dashboard",
            notificationId = PAUSED_NOTIF_ID
        )
    }

    private fun clearPausedNotice(context: Context) = NotificationManagerCompat.from(context).cancel(PAUSED_NOTIF_ID)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

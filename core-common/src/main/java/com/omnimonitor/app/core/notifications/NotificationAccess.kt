package com.omnimonitor.app.core.notifications

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** Whether OmniGuard's notifications reach the user, and the shortest way to turn them on. */
object NotificationAccess {
    private const val PREFS = "omni_notification_access"
    private const val KEY_ASKED = "permission_asked"

    fun isOn(context: Context): Boolean =
        hasPermission(context) && NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Also false when only this kind of notification was switched off in Settings. */
    fun isChannelOn(context: Context, channelId: String): Boolean =
        isOn(context) && context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** False when Android would answer without showing its dialog. Then only the settings page helps. */
    fun canAsk(activity: Activity?): Boolean {
        if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasPermission(activity)) return false
        val askedBefore = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false)
        return !askedBefore || activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun markAsked(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED, true).apply()
    }

    fun settingsIntent(context: Context): Intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

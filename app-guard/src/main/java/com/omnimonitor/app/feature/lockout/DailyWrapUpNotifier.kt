package com.omnimonitor.app.feature.lockout

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.core.database.dao.LockDao
import com.omniguard.app.GuardMainActivity
import java.time.Instant
import java.time.ZoneId

/**
 * Posts a calm, non-judgmental end-of-day usage summary notification once per cycleKey after 20:00.
 */
object DailyWrapUpNotifier {
    private const val PREFS = "omni_daily_wrapup"
    private const val KEY_ENABLED = "daily_wrapup_enabled"
    private const val KEY_LAST_SENT_CYCLE = "daily_wrapup_last_cycle"
    private const val CHANNEL_ID = "omniguard_daily_wrapup"
    private const val NOTIF_ID = 4309

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    suspend fun maybePostWrapUp(
        context: Context,
        dao: LockDao,
        ruleId: String,
        cycleKey: String,
        nowUtcMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        if (!isEnabled(context)) return false
        val hour = runCatching { Instant.ofEpochMilli(nowUtcMs).atZone(zoneId).hour }.getOrDefault(0)
        if (hour < 20) return false

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_LAST_SENT_CYCLE, null) == cycleKey) return false

        val journal = dao.getUsageJournal(ruleId, cycleKey)
        val report = UsageSessionAggregator.aggregate(journal, zoneId)
        if (report.totalMs < 60_000L) return false

        val totalMin = report.totalMs / 60_000L
        val topApp = report.appSummaries.firstOrNull()
        val topStr = if (topApp != null) {
            val label = GameLockoutCoordinator.getHumanAppLabel(context, topApp.packageName)
            val topMin = (topApp.totalMs / 60_000L).coerceAtLeast(1L)
            "$label (${topMin}m • ${topApp.whereLabel})"
        } else "tracked apps"

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Daily Focus Wrap-Up", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val tapIntent = PendingIntent.getActivity(
            context,
            7402,
            Intent(context, GuardMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "usage")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("Today's Focus Wrap-Up • ${totalMin}m total")
            .setContentText("Top: $topStr — Tap to see when & where")
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
            .build()
        runCatching { nm.notify(NOTIF_ID, notif) }
        prefs.edit().putString(KEY_LAST_SENT_CYCLE, cycleKey).apply()
        return true
    }
}

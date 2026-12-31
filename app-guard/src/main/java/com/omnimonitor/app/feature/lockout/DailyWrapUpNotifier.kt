package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.notifications.NotificationAccess
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.omniguard.app.GuardMainActivity
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import java.time.Instant
import java.time.ZoneId

/** Posts a calm summary of the day once per daily limit, in the evening. */
object DailyWrapUpNotifier {
    private const val PREFS = "omni_daily_wrapup"
    private const val KEY_ENABLED = "daily_wrapup_enabled"
    private const val KEY_LAST_SENT_CYCLE = "daily_wrapup_last_cycle"
    const val CHANNEL_ID = "omniguard_daily_wrapup"
    const val NOTIF_ID = 4309
    const val FIRST_HOUR = 20
    private const val RECHECK_MS = 5 * 60_000L

    @Volatile
    private var nextCheckElapsedMs = 0L

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    /** Called by the monitor on every round, whether or not a game is open. Reads the database only every few minutes. */
    suspend fun check(context: Context, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (nowElapsedMs < nextCheckElapsedMs || !isEnabled(context)) return
        nextCheckElapsedMs = nowElapsedMs + RECHECK_MS
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)?.takeIf { it.enabled } ?: return
        maybePostWrapUp(context, dao, rule, TrustedTimeClock.now(context = context).trustedUtcMs)
    }

    suspend fun maybePostWrapUp(
        context: Context,
        dao: LockDao,
        rule: LockRuleEntity,
        nowUtcMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        if (!isEnabled(context)) return false
        if (Instant.ofEpochMilli(nowUtcMs).atZone(zoneId).hour < FIRST_HOUR) return false

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtcMs, rule.zoneId, rule.resetHour)
        if (prefs.getString(KEY_LAST_SENT_CYCLE, null) == cycleKey) return false

        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Daily Focus Wrap-Up", NotificationManager.IMPORTANCE_LOW)
        )
        // Android drops a notification without the permission silently. The day must not count as sent then.
        if (!NotificationAccess.isChannelOn(context, CHANNEL_ID)) return false

        val report = UsageSessionAggregator.today(dao, rule, nowUtcMs, zoneId)
        if (report.totalMs < 60_000L) return false

        val posted = runCatching { nm.notify(NOTIF_ID, build(context, report)) }.isSuccess
        if (posted) prefs.edit().putString(KEY_LAST_SENT_CYCLE, cycleKey).apply()
        return posted
    }

    private fun build(context: Context, report: UsageBreakdownReport) = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_recent_history)
        .setContentTitle("Today's Focus Wrap-Up • ${formatUsageDuration(report.totalMs)}")
        .setContentText("Top: ${topApp(context, report)}")
        .setStyle(NotificationCompat.BigTextStyle().bigText("Top: ${topApp(context, report)}\nTap to see when and where."))
        .setAutoCancel(true)
        .setSilent(true)
        // The names of the apps stay off the lock screen.
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_recent_history)
                .setContentTitle("Today's Focus Wrap-Up")
                .build()
        )
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                7402,
                GuardMainActivity.usageIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun topApp(context: Context, report: UsageBreakdownReport): String {
        val top = report.appSummaries.first()
        val where = top.whereLabel.takeIf { it != "App" }?.let { " • $it" }.orEmpty()
        return "${GameLockoutCoordinator.getHumanAppLabel(context, top.packageName)} (${formatUsageDuration(top.totalMs)}$where)"
    }

    @VisibleForTesting
    internal fun resetForTest() {
        nextCheckElapsedMs = 0L
    }
}

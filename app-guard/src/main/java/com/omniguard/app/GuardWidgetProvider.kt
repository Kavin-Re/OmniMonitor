package com.omniguard.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.LockPolicyEngine
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * F-05: Lightweight home-screen widget showing today's remaining budget & Focus status.
 */
class GuardWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(7_000L) {
                    val dao = AppDatabase.getInstance(context).lockDao()
                    val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                    val cKey = LockPolicyEngine.computeCycleKey(nowUtc, rule?.zoneId ?: "UTC", rule?.resetHour ?: 4)
                    val usedMs = rule?.let { dao.getPoolUsage(it.ruleId, cKey)?.usedMs } ?: 0L
                    val graceMin = ParentCommandEngine.getHolidayGraceMinutes(context)
                    val budgetMin = ((rule?.dailyBudgetMs ?: (90 * 60_000L)) / 60_000L) + graceMin
                    val leftMin = (budgetMin - (usedMs / 60_000L)).coerceAtLeast(0L)
                    val openIntent = PendingIntent.getActivity(
                        context,
                        7101,
                        Intent(context, GuardMainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    for (widgetId in appWidgetIds) {
                        val views = RemoteViews(context.packageName, R.layout.guard_widget).apply {
                            setTextViewText(R.id.widget_title, "OmniGuard Focus")
                            setTextViewText(R.id.widget_status, "${leftMin}m left of ${budgetMin}m")
                            setOnClickPendingIntent(R.id.widget_root, openIntent)
                        }
                        appWidgetManager.updateAppWidget(widgetId, views)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

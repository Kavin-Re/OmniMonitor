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
import com.omnimonitor.app.feature.lockout.GrantsLedger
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
                    val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                    val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
                    val allowance = GrantsLedger.allowance(context, rule, nowUtc)
                    val usedMs = dao.getPoolUsage(rule.ruleId, allowance.cycleKey)?.usedMs ?: 0L
                    val budgetMin = allowance.effectiveBudgetMs / 60_000L
                    val leftMin = allowance.remainingMs(usedMs) / 60_000L
                    val status = if (allowance.lockNow) "Locked by the Primary Phone" else "${leftMin}m left of ${budgetMin}m"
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
                            setTextViewText(R.id.widget_status, status)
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

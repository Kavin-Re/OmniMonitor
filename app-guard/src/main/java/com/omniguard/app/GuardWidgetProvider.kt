package com.omniguard.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GrantsLedger
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.feature.lockout.UsageSessionAggregator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home-screen widget showing today's remaining budget, progress bar, top apps ("when & where"),
 * a manual Refresh button, and tap-to-open usage breakdown.
 */
class GuardWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_REFRESH_WIDGET = "com.omniguard.app.ACTION_REFRESH_WIDGET"

        fun requestUpdate(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(context, GuardWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val intent = Intent(context, GuardWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                }
                context.sendBroadcast(intent)
            }
        }

        fun requestPin(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            val mgr = AppWidgetManager.getInstance(context) ?: return false
            if (!mgr.isRequestPinAppWidgetSupported) return false
            return runCatching {
                mgr.requestPinAppWidget(ComponentName(context, GuardWidgetProvider::class.java), null, null)
            }.getOrDefault(false)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH_WIDGET) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, GuardWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                onUpdate(context, mgr, ids)
            }
        }
    }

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
                    val budgetMin = (allowance.effectiveBudgetMs / 60_000L).toInt().coerceAtLeast(1)
                    val usedMin = (usedMs / 60_000L).toInt().coerceAtLeast(0)
                    val leftMin = (allowance.remainingMs(usedMs) / 60_000L).toInt().coerceAtLeast(0)
                    val pct = ((usedMin * 100) / budgetMin).coerceIn(0, 100)
                    val status = if (allowance.lockNow) {
                        "Locked by the Primary Phone"
                    } else {
                        "${leftMin}m left • ${usedMin}m / ${budgetMin}m used"
                    }

                    val journal = dao.getUsageJournal(rule.ruleId, allowance.cycleKey)
                    val breakdown = UsageSessionAggregator.aggregate(journal)
                    val topLine = if (breakdown.appSummaries.isEmpty()) {
                        "No tracked app usage yet today"
                    } else {
                        breakdown.appSummaries.take(2).joinToString(" • ") { app ->
                            val lbl = GameLockoutCoordinator.getHumanAppLabel(context, app.packageName)
                            val mins = (app.totalMs / 60_000L).coerceAtLeast(1L)
                            "$lbl ${mins}m"
                        }
                    }

                    val openIntent = PendingIntent.getActivity(
                        context,
                        7101,
                        Intent(context, GuardMainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra("navigate_to", "usage")
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val refreshIntent = PendingIntent.getBroadcast(
                        context,
                        7102,
                        Intent(context, GuardWidgetProvider::class.java).apply { action = ACTION_REFRESH_WIDGET },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    for (widgetId in appWidgetIds) {
                        val views = RemoteViews(context.packageName, R.layout.guard_widget).apply {
                            setTextViewText(R.id.widget_title, "OmniGuard Focus")
                            setTextViewText(R.id.widget_status, status)
                            setTextViewText(R.id.widget_apps, topLine)
                            setProgressBar(R.id.widget_progress, 100, pct, false)
                            setOnClickPendingIntent(R.id.widget_root, openIntent)
                            setOnClickPendingIntent(R.id.widget_refresh, refreshIntent)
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

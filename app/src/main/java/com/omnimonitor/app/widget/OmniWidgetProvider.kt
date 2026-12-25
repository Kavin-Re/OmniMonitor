package com.omnimonitor.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.omnimonitor.app.MainActivity
import com.omnimonitor.app.R
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.LockPolicyEngine
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.screentime.ScreenTimeTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class OmniWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val battery = BatteryTelemetry(appCtx).sample()
                val net = NetworkTelemetry(appCtx).sample()
                val screen = ScreenTimeTelemetry(appCtx).collectLast24Hours()

                val focusSummary = runCatching {
                    val dao = AppDatabase.getInstance(appCtx).lockDao()
                    val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
                    if (rule == null || !rule.enabled) {
                        "Focus Pool: Paused"
                    } else {
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
                        val used = dao.getPoolUsage(rule.ruleId, cycleKey)?.usedMs ?: 0L
                        val graceMs = ParentCommandEngine.getHolidayGraceMinutes(appCtx) * 60_000L
                        val leftMin = (((rule.dailyBudgetMs + graceMs) - used).coerceAtLeast(0L)) / 60_000L
                        "Focus Pool: ${leftMin}m left today"
                    }
                }.getOrDefault("Focus Pool: Ready")

                val launchIntent = PendingIntent.getActivity(
                    appCtx,
                    0,
                    Intent(appCtx, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                appWidgetIds.forEach { widgetId ->
                    val views = RemoteViews(appCtx.packageName, R.layout.omni_widget).apply {
                        setTextViewText(R.id.widget_battery, "Battery: ${battery.levelPercent}% (${battery.statusLabel})")
                        setTextViewText(R.id.widget_data, "24h Mobile: ${FormatUtils.formatBytes(net.mobileBytes24h)}")
                        setTextViewText(
                            R.id.widget_screen,
                            if (screen.hasPermission) "Screen Time: ${FormatUtils.formatDuration(screen.totalScreenTimeMs)}"
                            else "Screen Time: Needs Access"
                        )
                        setTextViewText(R.id.widget_focus, focusSummary)
                        setOnClickPendingIntent(R.id.widget_root, launchIntent)
                    }
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

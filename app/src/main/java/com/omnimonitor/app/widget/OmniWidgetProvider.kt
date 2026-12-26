package com.omnimonitor.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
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
import kotlinx.coroutines.withTimeoutOrNull

class OmniWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_REFRESH_WIDGET = "com.omnimonitor.app.ACTION_REFRESH_WIDGET"
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH_WIDGET) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, OmniWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                onUpdate(context, mgr, ids)
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        onUpdate(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(8_000L) {
                    val battery = BatteryTelemetry(appCtx).sample()
                    val net = NetworkTelemetry(appCtx).sampleSpeedOnly()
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
                    val refreshIntent = PendingIntent.getBroadcast(
                        appCtx,
                        1,
                        Intent(appCtx, OmniWidgetProvider::class.java).setAction(ACTION_REFRESH_WIDGET),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    appWidgetIds.forEach { widgetId ->
                        val minWidth = appWidgetManager.getAppWidgetOptions(widgetId)
                            .getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
                        val isCompact = minWidth < 160
                        val views = RemoteViews(appCtx.packageName, R.layout.omni_widget).apply {
                            setTextViewText(R.id.widget_battery, "Battery: ${battery.levelPercent}% (${battery.statusLabel})")
                            setTextViewText(
                                R.id.widget_data,
                                "Speed: ↓${FormatUtils.formatBytesPerSec(net.rxBytesPerSec)} ↑${FormatUtils.formatBytesPerSec(net.txBytesPerSec)}"
                            )
                            setViewVisibility(R.id.widget_screen, if (isCompact) View.GONE else View.VISIBLE)
                            setTextViewText(
                                R.id.widget_screen,
                                if (screen.hasPermission) "Screen Time: ${FormatUtils.formatDuration(screen.totalScreenTimeMs)}"
                                else "Screen Time: Needs Access"
                            )
                            setTextViewText(R.id.widget_focus, focusSummary)
                            setOnClickPendingIntent(R.id.widget_root, launchIntent)
                            setOnClickPendingIntent(R.id.widget_refresh, refreshIntent)
                        }
                        appWidgetManager.updateAppWidget(widgetId, views)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

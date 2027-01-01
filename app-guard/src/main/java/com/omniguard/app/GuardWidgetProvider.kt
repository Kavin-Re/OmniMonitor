package com.omniguard.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GrantsLedger
import com.omnimonitor.app.feature.lockout.GuardStatus
import com.omnimonitor.app.feature.lockout.GuardStatusResolver
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import com.omnimonitor.app.feature.lockout.UsageSessionAggregator
import com.omnimonitor.app.feature.lockout.formatUsageDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the widget says. */
internal data class WidgetContent(val status: String, val used: String, val apps: String, val percent: Int)

/** Home screen widget: the time left today, the apps used most, a refresh button, and a tap to the usage view. */
class GuardWidgetProvider : AppWidgetProvider() {
    /** How much fits. The heights are those of the rows in guard_widget.xml. */
    internal enum class Size(val minHeightDp: Int) { SMALL(0), MEDIUM(64), LARGE(104) }

    companion object {
        const val ACTION_REFRESH_WIDGET = "com.omniguard.app.ACTION_REFRESH_WIDGET"
        private const val REQUEST_OPEN = 7101
        private const val REQUEST_REFRESH = 7102
        private const val LOAD_TIMEOUT_MS = 7_000L
        private val UNKNOWN = WidgetContent("Tap to open", "Today's numbers could not be read", "", 0)

        fun requestUpdate(context: Context) {
            runCatching {
                val ids = widgetIds(context)
                if (ids.isEmpty()) return
                context.sendBroadcast(
                    Intent(context, GuardWidgetProvider::class.java)
                        .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                )
            }
        }

        /** Returns false when the home screen cannot add a widget on request. Many cannot. */
        fun requestPin(context: Context): Boolean = runCatching {
            val manager = AppWidgetManager.getInstance(context)
            manager.isRequestPinAppWidgetSupported &&
                manager.requestPinAppWidget(ComponentName(context, GuardWidgetProvider::class.java), null, null)
        }.getOrDefault(false)

        /** Empty on a phone whose Android has no widgets. */
        private fun widgetIds(context: Context): IntArray =
            AppWidgetManager.getInstance(context)
                ?.getAppWidgetIds(ComponentName(context, GuardWidgetProvider::class.java)) ?: IntArray(0)

        @VisibleForTesting
        internal suspend fun load(context: Context): WidgetContent {
            val dao = AppDatabase.getInstance(context).lockDao()
            val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
            val (status, rule, usedMs) = GuardStatusResolver.load(context, nowUtc)
            val allowance = GrantsLedger.allowance(context, rule, nowUtc)
            val budgetMs = allowance.effectiveBudgetMs
            val leftMs = allowance.remainingMs(usedMs)
            val top = UsageSessionAggregator.today(dao, rule, nowUtc).appSummaries.take(2)
            fun time(ms: Long) = if (ms <= 0L) "0m" else formatUsageDuration(ms)
            fun clock(utc: Long) = GuardStatusResolver.formatUntilClock(utc)
            val headline = when (status) {
                GuardStatus.Paused -> "Limit is paused"
                is GuardStatus.ParentMode -> "Parent Mode on"
                is GuardStatus.LockedByParent -> "Paused by a parent"
                is GuardStatus.StudySprint -> "Study sprint until ${clock(status.untilUtc)}"
                is GuardStatus.Pass -> "Pass active until ${clock(status.untilUtc)}"
                is GuardStatus.NightQuiet -> "Night Quiet until ${clock(status.untilUtc)}"
                is GuardStatus.Study -> "Study time until ${clock(status.untilUtc)}"
                is GuardStatus.Break -> "Break until ${clock(status.untilUtc)}"
                is GuardStatus.SaveGrace -> "${time(status.leftMs)} left to save"
                is GuardStatus.Exhausted -> "No time left today"
                is GuardStatus.Available -> "${time(status.leftMs)} left"
            }
            val detail = when (status) {
                is GuardStatus.NightQuiet,
                is GuardStatus.Study,
                is GuardStatus.StudySprint,
                is GuardStatus.Break ->
                    if (leftMs > 0L) "${time(leftMs)} kept for today" else "${time(usedMs)} of ${time(budgetMs)} used"
                else -> "${time(usedMs)} of ${time(budgetMs)} used"
            }
            return WidgetContent(
                status = headline,
                used = detail,
                apps = if (top.isEmpty()) "No limited app used yet" else top.joinToString(" • ") {
                    "${GameLockoutCoordinator.getHumanAppLabel(context, it.packageName)} ${time(it.totalMs)}"
                },
                percent = if (budgetMs <= 0L) 100 else (usedMs * 100 / budgetMs).toInt().coerceIn(0, 100)
            )
        }

        @VisibleForTesting
        internal fun render(context: Context, content: WidgetContent, size: Size): RemoteViews =
            RemoteViews(context.packageName, R.layout.guard_widget).apply {
                fun show(id: Int, visible: Boolean) = setViewVisibility(id, if (visible) View.VISIBLE else View.GONE)
                setTextViewText(R.id.widget_status, content.status)
                setTextViewText(R.id.widget_used, content.used)
                setTextViewText(R.id.widget_apps, content.apps)
                setProgressBar(R.id.widget_progress, 100, content.percent, false)
                show(R.id.widget_progress, size >= Size.MEDIUM)
                show(R.id.widget_used, size == Size.LARGE)
                show(R.id.widget_apps, size == Size.LARGE && content.apps.isNotEmpty())
                show(R.id.widget_refresh, true)
                show(R.id.widget_refreshing, false)
                setContentDescription(R.id.widget_progress, content.used)
                setOnClickPendingIntent(
                    R.id.widget_root,
                    PendingIntent.getActivity(
                        context, REQUEST_OPEN, GuardMainActivity.usageIntent(context),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                setOnClickPendingIntent(
                    R.id.widget_refresh,
                    PendingIntent.getBroadcast(
                        context, REQUEST_REFRESH,
                        Intent(context, GuardWidgetProvider::class.java).setAction(ACTION_REFRESH_WIDGET),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }

        internal fun sizeFor(heightDp: Int): Size = Size.entries.last { heightDp >= it.minHeightDp }

        private fun viewsFor(context: Context, manager: AppWidgetManager, id: Int, content: WidgetContent): RemoteViews {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return RemoteViews(Size.entries.associate { SizeF(1f, it.minHeightDp.toFloat().coerceAtLeast(1f)) to render(context, content, it) })
            }
            // Before Android 12 the home screen gives one height for each orientation.
            val options = manager.getAppWidgetOptions(id)
            val portrait = context.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
            val height = options.getInt(
                if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
            )
            return render(context, content, if (height == 0) Size.MEDIUM else sizeFor(height))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_REFRESH_WIDGET) return
        val ids = widgetIds(context)
        if (ids.isEmpty()) return
        val manager = AppWidgetManager.getInstance(context)
        val busy = RemoteViews(context.packageName, R.layout.guard_widget).apply {
            setViewVisibility(R.id.widget_refresh, View.INVISIBLE)
            setViewVisibility(R.id.widget_refreshing, View.VISIBLE)
        }
        runCatching { manager.partiallyUpdateAppWidget(ids, busy) }
        onUpdate(context, manager, ids)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle?) {
        // From Android 12 on the home screen picks the fitting layout itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) onUpdate(context, manager, intArrayOf(id))
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        // Null when this was not called for a broadcast.
        val pending: PendingResult? = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Always drawn, also after a failure, so that the refresh spinner never stays.
                val content = withTimeoutOrNull(LOAD_TIMEOUT_MS) { runCatching { load(context) }.getOrNull() } ?: UNKNOWN
                for (id in appWidgetIds) {
                    runCatching { appWidgetManager.updateAppWidget(id, viewsFor(context, appWidgetManager, id, content)) }
                }
            } finally {
                pending?.finish()
            }
        }
    }
}

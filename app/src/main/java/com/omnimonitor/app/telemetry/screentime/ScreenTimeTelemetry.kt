package com.omnimonitor.app.telemetry.screentime

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import com.omnimonitor.app.core.PermissionChecker

data class AppUsageEntry(
    val packageName: String,
    val appName: String,
    val foregroundTimeMs: Long,
    val lastTimeUsedMs: Long
)

data class ScreenTimeSnapshot(
    val totalScreenTimeMs: Long = 0L,
    val apps: List<AppUsageEntry> = emptyList(),
    val hasPermission: Boolean = false
)

class ScreenTimeTelemetry(private val context: Context) {
    fun collectLast24Hours(): ScreenTimeSnapshot {
        if (!PermissionChecker.hasUsageStatsPermission(context)) {
            return ScreenTimeSnapshot(hasPermission = false)
        }

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val start = end - 24L * 60L * 60L * 1000L

        val stats = usm.queryAndAggregateUsageStats(start, end)
        val pm = context.packageManager

        val entries = stats.values
            .filter { it.totalTimeInForeground > 0L }
            .map { stat ->
                val label = try {
                    val info = pm.getApplicationInfo(stat.packageName, 0)
                    pm.getApplicationLabel(info).toString()
                } catch (_: PackageManager.NameNotFoundException) {
                    stat.packageName
                }
                AppUsageEntry(
                    packageName = stat.packageName,
                    appName = label,
                    foregroundTimeMs = stat.totalTimeInForeground,
                    lastTimeUsedMs = stat.lastTimeUsed
                )
            }
            .sortedByDescending { it.foregroundTimeMs }

        return ScreenTimeSnapshot(
            totalScreenTimeMs = entries.sumOf { it.foregroundTimeMs },
            apps = entries,
            hasPermission = true
        )
    }
}

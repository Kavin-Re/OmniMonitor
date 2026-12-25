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
    val unusedApps30d: List<AppUsageEntry> = emptyList(),
    val ownStandbyBucket: String = "Unknown",
    val hasPermission: Boolean = false
)

class ScreenTimeTelemetry(private val context: Context) {
    fun collectLast24Hours(): ScreenTimeSnapshot {
        if (!PermissionChecker.hasUsageStatsPermission(context)) {
            return ScreenTimeSnapshot(hasPermission = false)
        }

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return ScreenTimeSnapshot(hasPermission = false)
        val end = System.currentTimeMillis()
        val start24h = end - 24L * 60L * 60L * 1000L
        val start30d = end - 30L * 24L * 60L * 60L * 1000L

        val stats = runCatching { usm.queryAndAggregateUsageStats(start24h, end) }.getOrNull().orEmpty()
        val stats30d = runCatching { usm.queryAndAggregateUsageStats(start30d, end) }.getOrNull().orEmpty()
        val pm = context.packageManager

        val entries = stats.values
            .filter { it.totalTimeInForeground > 0L }
            .map { stat ->
                AppUsageEntry(
                    packageName = stat.packageName,
                    appName = resolveAppLabel(pm, stat.packageName),
                    foregroundTimeMs = stat.totalTimeInForeground,
                    lastTimeUsedMs = stat.lastTimeUsed
                )
            }
            .sortedByDescending { it.foregroundTimeMs }

        val unusedCutoff = end - 30L * 24L * 60L * 60L * 1000L
        val unused = stats30d.values
            .filter { it.lastTimeUsed in 1L..unusedCutoff }
            .map { stat ->
                AppUsageEntry(
                    packageName = stat.packageName,
                    appName = resolveAppLabel(pm, stat.packageName),
                    foregroundTimeMs = stat.totalTimeInForeground,
                    lastTimeUsedMs = stat.lastTimeUsed
                )
            }
            .take(15)

        val bucketLabel = try {
            when (usm.appStandbyBucket) {
                UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "Active"
                UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "Working Set"
                UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "Frequent"
                UsageStatsManager.STANDBY_BUCKET_RARE -> "Rare"
                UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "Restricted"
                else -> "Code ${usm.appStandbyBucket}"
            }
        } catch (_: Exception) {
            "Unavailable"
        }

        return ScreenTimeSnapshot(
            totalScreenTimeMs = entries.sumOf { it.foregroundTimeMs },
            apps = entries,
            unusedApps30d = unused,
            ownStandbyBucket = bucketLabel,
            hasPermission = true
        )
    }

    private fun resolveAppLabel(pm: PackageManager, packageName: String): String = try {
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (_: Exception) {
        packageName
    }
}

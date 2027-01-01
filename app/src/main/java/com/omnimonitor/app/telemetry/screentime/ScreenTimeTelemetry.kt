package com.omnimonitor.app.telemetry.screentime

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.omnimonitor.app.core.usage.UsageEventStream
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

        val pm = context.packageManager

        val entries = UsageEventStream.sessions(context, start24h, end).groupBy { it.packageName }
            .map { (pkg, use) -> AppUsageEntry(pkg, resolveAppLabel(pm, pkg), use.sumOf { it.durationMs }, use.maxOf { it.endMs }) }
            .sortedByDescending { it.foregroundTimeMs }

        val stats30d = runCatching { usm.queryAndAggregateUsageStats(start30d, end) }.getOrNull()
        // Without any statistics every app would look unused.
        val unused = if (stats30d.isNullOrEmpty()) emptyList() else openableApps(pm)
            .filter { it.packageName != context.packageName && it.firstInstallTime < start30d }
            .map { it.packageName to (stats30d[it.packageName]?.lastTimeUsed ?: 0L) }
            .filter { (_, lastUsed) -> lastUsed < start30d }
            .map { (pkg, lastUsed) -> AppUsageEntry(pkg, resolveAppLabel(pm, pkg), 0L, lastUsed) }
            .sortedBy { it.appName.lowercase() }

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

    private fun openableApps(pm: PackageManager): List<PackageInfo> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName }.distinct()
            .mapNotNull { runCatching { pm.getPackageInfo(it, 0) }.getOrNull() }
    }

    private fun resolveAppLabel(pm: PackageManager, packageName: String): String = try {
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (_: Exception) {
        packageName
    }
}

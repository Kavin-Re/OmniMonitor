package com.omnimonitor.app.telemetry.screentime

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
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

        val pm = context.packageManager

        val events = runCatching { readEvents(usm, start24h - LOOK_BACK_MS, end) }.getOrDefault(emptyList())
        val entries = foregroundUse(events, start24h, end)
            .map { (pkg, use) -> AppUsageEntry(pkg, resolveAppLabel(pm, pkg), use.totalMs, use.lastMs) }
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

    private fun readEvents(usm: UsageStatsManager, start: Long, end: Long): List<ActivityEvent> {
        val events = usm.queryEvents(start, end) ?: return emptyList()
        val event = UsageEvents.Event()
        return buildList {
            while (events.getNextEvent(event)) {
                val kind = when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> ActivityEvent.Kind.OPENED
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> ActivityEvent.Kind.LEFT
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> ActivityEvent.Kind.ALL_LEFT
                    UsageEvents.Event.DEVICE_STARTUP -> ActivityEvent.Kind.RESTARTED
                    else -> continue
                }
                add(ActivityEvent(event.timeStamp, kind, event.packageName.orEmpty(), event.className.orEmpty()))
            }
        }
    }

    private fun resolveAppLabel(pm: PackageManager, packageName: String): String = try {
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (_: Exception) {
        packageName
    }

    companion object {
        /** An app that was already open when the 24 hours began is found this far back. */
        private const val LOOK_BACK_MS = 3L * 60L * 60L * 1000L

        /** Time on screen per app, counting only what lies between [start] and [end]. */
        internal fun foregroundUse(events: List<ActivityEvent>, start: Long, end: Long): Map<String, ForegroundUse> {
            val open = mutableMapOf<String, Pair<Long, MutableSet<String>>>()
            val seen = mutableSetOf<String>()
            val result = mutableMapOf<String, ForegroundUse>()
            fun add(pkg: String, from: Long, to: Long) {
                val ms = minOf(to, end) - maxOf(from, start)
                if (ms <= 0L) return
                val before = result[pkg]
                result[pkg] = ForegroundUse((before?.totalMs ?: 0L) + ms, minOf(to, end))
            }
            fun closeAll(at: Long) {
                open.forEach { (pkg, session) -> add(pkg, session.first, at) }
                open.clear()
            }
            var previousAt = start
            for (event in events) {
                val pkg = event.packageName
                when (event.kind) {
                    ActivityEvent.Kind.OPENED -> open.getOrPut(pkg) { event.atMs to mutableSetOf() }.second += event.activity
                    ActivityEvent.Kind.LEFT -> {
                        val session = open[pkg]
                        if (session == null) {
                            // Left without having been opened: it was open since before the first event.
                            if (pkg !in seen) add(pkg, start, event.atMs)
                        } else if (session.second.remove(event.activity) && session.second.isEmpty()) {
                            add(pkg, session.first, event.atMs)
                            open.remove(pkg)
                        }
                    }
                    ActivityEvent.Kind.ALL_LEFT -> closeAll(event.atMs)
                    // The phone went off without saying so. The time in between was not use.
                    ActivityEvent.Kind.RESTARTED -> closeAll(previousAt)
                }
                seen += pkg
                previousAt = event.atMs
            }
            closeAll(end)
            return result
        }
    }
}

internal data class ActivityEvent(val atMs: Long, val kind: Kind, val packageName: String = "", val activity: String = "") {
    enum class Kind { OPENED, LEFT, ALL_LEFT, RESTARTED }
}

internal data class ForegroundUse(val totalMs: Long, val lastMs: Long)

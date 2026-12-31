package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import java.time.Instant
import java.time.ZoneId

data class AppTimeSummary(
    val packageName: String,
    val totalMs: Long,
    val sessionCount: Int,
    val shareFraction: Float,
    val whereLabel: String = "App"
)

data class UsageSessionBlock(
    val packageName: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val durationMs: Long,
    val timeOfDay: String,
    val whereLabel: String = "App",
    val sourceTag: String = "TICK"
)

data class UsageBreakdownReport(
    val totalMs: Long,
    val appSummaries: List<AppTimeSummary>,
    val sessions: List<UsageSessionBlock>,
    val byTimeOfDayMs: Map<String, Long>
)

/**
 * Aggregates raw 1.5s LockUsageJournalEntity ticks into human-readable session blocks,
 * per-app totals, and time-of-day rhythm buckets for non-judgmental self-inspection.
 */
object UsageSessionAggregator {
    private const val MERGE_GAP_MS = 180_000L // 3-minute gap merges into same session

    fun encodeSource(
        base: String,
        browserLabel: String? = null,
        domain: String? = null,
        isPip: Boolean = false
    ): String = when {
        !browserLabel.isNullOrBlank() && !domain.isNullOrBlank() -> "$base|$browserLabel|$domain"
        isPip -> "$base|PiP"
        else -> base
    }

    fun formatWhereLabel(source: String): String {
        val parts = source.split('|')
        return when {
            parts.size >= 3 -> "${parts[1]} • ${parts[2]}"
            parts.size == 2 && parts[1].equals("PiP", ignoreCase = true) -> "Picture-in-Picture"
            parts.getOrNull(0) == "COUNT_ONLY" -> "Count-Only"
            else -> "App"
        }
    }

    fun aggregate(
        entries: List<LockUsageJournalEntity>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): UsageBreakdownReport {
        if (entries.isEmpty()) {
            return UsageBreakdownReport(0L, emptyList(), emptyList(), emptyMap())
        }
        val sessions = mutableListOf<UsageSessionBlock>()
        entries.groupBy { it.packageName }.forEach { (pkg, pkgEntries) ->
            val sorted = pkgEntries.sortedBy { it.recordedAtUtc }
            var curStart = (sorted.first().recordedAtUtc - sorted.first().deltaMs).coerceAtLeast(0L)
            var curEnd = sorted.first().recordedAtUtc
            var curDur = sorted.first().deltaMs.coerceAtLeast(0L)
            var curSource = sorted.first().source

            for (i in 1 until sorted.size) {
                val e = sorted[i]
                val gap = e.recordedAtUtc - curEnd
                if (gap in 0L..MERGE_GAP_MS && formatWhereLabel(e.source) == formatWhereLabel(curSource)) {
                    curEnd = e.recordedAtUtc
                    curDur += e.deltaMs.coerceAtLeast(0L)
                } else {
                    if (curDur > 0L) {
                        sessions += UsageSessionBlock(
                            packageName = pkg,
                            startUtcMs = curStart,
                            endUtcMs = curEnd,
                            durationMs = curDur,
                            timeOfDay = bucketForTime(curStart, zoneId),
                            whereLabel = formatWhereLabel(curSource),
                            sourceTag = curSource
                        )
                    }
                    curStart = (e.recordedAtUtc - e.deltaMs).coerceAtLeast(0L)
                    curEnd = e.recordedAtUtc
                    curDur = e.deltaMs.coerceAtLeast(0L)
                    curSource = e.source
                }
            }
            if (curDur > 0L) {
                sessions += UsageSessionBlock(
                    packageName = pkg,
                    startUtcMs = curStart,
                    endUtcMs = curEnd,
                    durationMs = curDur,
                    timeOfDay = bucketForTime(curStart, zoneId),
                    whereLabel = formatWhereLabel(curSource),
                    sourceTag = curSource
                )
            }
        }
        sessions.sortBy { it.startUtcMs }

        val totalMs = sessions.sumOf { it.durationMs }.coerceAtLeast(1L)
        val byPkg = sessions.groupBy { it.packageName }
        val appSummaries = byPkg.map { (pkg, pkgSessions) ->
            val pkgTotal = pkgSessions.sumOf { it.durationMs }
            val primaryWhere = pkgSessions
                .groupBy { it.whereLabel }
                .maxByOrNull { (_, grp) -> grp.sumOf { it.durationMs } }
                ?.key ?: "App"
            AppTimeSummary(
                packageName = pkg,
                totalMs = pkgTotal,
                sessionCount = pkgSessions.size,
                shareFraction = (pkgTotal.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f),
                whereLabel = primaryWhere
            )
        }.sortedByDescending { it.totalMs }

        val byBucket = linkedMapOf<String, Long>()
        sessions.forEach { s ->
            byBucket[s.timeOfDay] = (byBucket[s.timeOfDay] ?: 0L) + s.durationMs
        }

        return UsageBreakdownReport(
            totalMs = sessions.sumOf { it.durationMs },
            appSummaries = appSummaries,
            sessions = sessions.sortedByDescending { it.startUtcMs },
            byTimeOfDayMs = byBucket
        )
    }

    private fun bucketForTime(utcMs: Long, zoneId: ZoneId): String {
        val hour = Instant.ofEpochMilli(utcMs).atZone(zoneId).hour
        return when (hour) {
            in 5..11 -> "Morning"
            in 12..16 -> "Afternoon"
            in 17..20 -> "Evening"
            else -> "Night"
        }
    }
}

package com.omnimonitor.app.core.timeline

data class RawUsageTransition(
    val packageName: String,
    val timestampUtc: Long,
    val isResumed: Boolean // true = RESUMED, false = PAUSED
)

data class PairedUsageSession(
    val packageName: String,
    val startUtc: Long,
    val endUtc: Long,
    val closedCleanly: Boolean
)

object UsageAndTimelineDepth {
    fun pairUsageTransitions(
        transitions: List<RawUsageTransition>,
        windowEndUtc: Long
    ): List<PairedUsageSession> {
        val sorted = transitions.sortedBy { it.timestampUtc }
        val openStarts = mutableMapOf<String, Long>()
        val sessions = mutableListOf<PairedUsageSession>()

        for (t in sorted) {
            if (t.isResumed) {
                openStarts.putIfAbsent(t.packageName, t.timestampUtc)
            } else {
                val start = openStarts.remove(t.packageName) ?: continue
                if (t.timestampUtc >= start) {
                    sessions += PairedUsageSession(t.packageName, start, t.timestampUtc, closedCleanly = true)
                }
            }
        }
        // Close any dangling RESUMED events cleanly at windowEndUtc
        for ((pkg, start) in openStarts) {
            if (windowEndUtc >= start) {
                sessions += PairedUsageSession(pkg, start, windowEndUtc, closedCleanly = false)
            }
        }
        return sessions.sortedBy { it.startUtc }
    }

    /**
     * CUSUM change-point detection on a numeric telemetry series.
     * Returns indices where cumulative upward shift exceeds threshold.
     */
    fun detectCusumChangePoints(values: List<Double>, drift: Double = 0.5, threshold: Double = 5.0): List<Int> {
        if (values.size < 3) return emptyList()
        val mean = values.average()
        var sPos = 0.0
        val changePoints = mutableListOf<Int>()
        values.forEachIndexed { idx, v ->
            sPos = maxOf(0.0, sPos + (v - mean - drift))
            if (sPos > threshold) {
                changePoints += idx
                sPos = 0.0
            }
        }
        return changePoints
    }

    /**
     * Matches notification timestamps within ±3s of screen-on events as coincidences (never claiming cause).
     */
    fun findWakeCoincidences(
        screenOnTimestampsUtc: List<Long>,
        notificationTimestampsUtc: List<Long>,
        windowMs: Long = 3_000L
    ): List<Pair<Long, Long>> {
        val matches = mutableListOf<Pair<Long, Long>>()
        for (screenTs in screenOnTimestampsUtc) {
            val notif = notificationTimestampsUtc.firstOrNull { kotlin.math.abs(screenTs - it) <= windowMs }
            if (notif != null) {
                matches += screenTs to notif
            }
        }
        return matches
    }

    fun computeDeepSleepPercent(elapsedRealtimeMs: Long, uptimeMs: Long): Double {
        if (elapsedRealtimeMs <= 0L) return 0.0
        val deepSleep = (elapsedRealtimeMs - uptimeMs).coerceAtLeast(0L)
        return (deepSleep * 100.0) / elapsedRealtimeMs
    }
}

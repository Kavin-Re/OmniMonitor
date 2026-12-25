package com.omnimonitor.app.feature.lockout

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

data class LockScheduleWindow(
    val id: String,
    val name: String,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val daysOfWeek: Set<DayOfWeek> = DayOfWeek.entries.toSet(),
    val zoneId: String = "UTC",
    val enabled: Boolean = false
)

object ScheduleAndBurstEngine {
    fun isWithinSchedule(window: LockScheduleWindow, trustedUtcMs: Long): Boolean {
        if (!window.enabled) return false
        val zone = runCatching { ZoneId.of(window.zoneId) }.getOrElse { ZoneId.of("UTC") }
        val zoned = Instant.ofEpochMilli(trustedUtcMs).atZone(zone)
        val minuteNow = zoned.hour * 60 + zoned.minute

        return if (window.startMinuteOfDay <= window.endMinuteOfDay) {
            zoned.dayOfWeek in window.daysOfWeek &&
                minuteNow in window.startMinuteOfDay until window.endMinuteOfDay
        } else {
            // Overnight window (e.g. 22:30 -> 06:30):
            // After startMinute -> belongs to today's dayOfWeek; before endMinute -> belongs to yesterday's dayOfWeek.
            if (minuteNow >= window.startMinuteOfDay) {
                zoned.dayOfWeek in window.daysOfWeek
            } else if (minuteNow < window.endMinuteOfDay) {
                zoned.dayOfWeek.minus(1) in window.daysOfWeek
            } else {
                false
            }
        }
    }

    private val launchHistory = mutableMapOf<String, MutableList<Long>>()

    @Synchronized
    fun recordLaunchAndCheckBurst(
        packageName: String,
        nowElapsedMs: Long,
        windowMs: Long = 15L * 60_000L,
        maxLaunches: Int = 6
    ): Boolean {
        if (launchHistory.size > 128) launchHistory.clear()
        val list = launchHistory.getOrPut(packageName) { mutableListOf() }
        list.removeAll { nowElapsedMs - it > windowMs }
        list += nowElapsedMs
        return list.size > maxLaunches
    }

    @Synchronized
    fun clearBurstHistory() {
        launchHistory.clear()
    }
}

package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZonedDateTime

class ScheduleAndBurstTest {
    @Test
    fun overnightSleepSchedule_andSameDayStudySchedule_workAccurately() {
        val sleep = LockScheduleWindow(
            id = "sleep",
            name = "Sleep",
            startMinuteOfDay = 22 * 60 + 30, // 22:30
            endMinuteOfDay = 6 * 60 + 30,    // 06:30
            daysOfWeek = setOf(DayOfWeek.FRIDAY),
            zoneId = "UTC",
            enabled = true
        )
        val friNight = ZonedDateTime.parse("2026-12-25T23:00:00Z").toInstant().toEpochMilli() // Friday 23:00
        val satMorning = ZonedDateTime.parse("2026-12-26T05:30:00Z").toInstant().toEpochMilli() // Saturday 05:30 (from Fri night)
        val satMidday = ZonedDateTime.parse("2026-12-26T12:00:00Z").toInstant().toEpochMilli()

        assertTrue(ScheduleAndBurstEngine.isWithinSchedule(sleep, friNight))
        assertTrue(ScheduleAndBurstEngine.isWithinSchedule(sleep, satMorning))
        assertFalse(ScheduleAndBurstEngine.isWithinSchedule(sleep, satMidday))
    }

    @Test
    fun launchBurstDetector_triggersAfterMaxLaunchesInWindow() {
        ScheduleAndBurstEngine.clearBurstHistory()
        val pkg = "com.game.burst"
        repeat(6) { idx ->
            assertFalse(ScheduleAndBurstEngine.recordLaunchAndCheckBurst(pkg, nowElapsedMs = 1_000L + idx * 10_000L))
        }
        // 7th launch within 15m triggers burst
        assertTrue(ScheduleAndBurstEngine.recordLaunchAndCheckBurst(pkg, nowElapsedMs = 70_000L))
    }
}

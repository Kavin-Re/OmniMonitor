package com.omnimonitor.app.core.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPass2Test {
    @Test
    fun pairing_cusum_coincidences_andDeepSleepWork() {
        val sessions = UsageAndTimelineDepth.pairUsageTransitions(
            listOf(
                RawUsageTransition("com.a", 1000L, true),
                RawUsageTransition("com.a", 5000L, false),
                RawUsageTransition("com.b", 6000L, true) // unclosed crash/active
            ),
            windowEndUtc = 10_000L
        )
        assertEquals(2, sessions.size)
        assertTrue(sessions[0].closedCleanly)
        assertFalse(sessions[1].closedCleanly)
        assertEquals(4000L, sessions[1].endUtc - sessions[1].startUtc)

        val cusum = UsageAndTimelineDepth.detectCusumChangePoints(listOf(1.0, 1.0, 1.0, 10.0, 12.0, 12.0), drift = 0.5, threshold = 4.0)
        assertTrue(cusum.isNotEmpty())

        val coincidences = UsageAndTimelineDepth.findWakeCoincidences(listOf(10_000L, 50_000L), listOf(8_500L, 90_000L))
        assertEquals(1, coincidences.size)

        assertEquals(75.0, UsageAndTimelineDepth.computeDeepSleepPercent(100_000L, 25_000L), 0.01)
    }
}

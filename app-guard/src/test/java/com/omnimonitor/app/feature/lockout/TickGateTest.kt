package com.omnimonitor.app.feature.lockout

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TickGateTest {
    @Test
    fun aHundredEventsInOneSecondCauseTwoTicks_andTheLastEventIsNotLost() = runTest {
        val ticks = mutableListOf<Long>()
        val gate = TickGate(backgroundScope) { ticks += currentTime }
        repeat(100) {
            gate.request()
            delay(10)
        }
        delay(5_000)
        assertEquals(listOf(0L, 1_000L), ticks)
        gate.request()
        delay(1)
        assertEquals(3, ticks.size)
    }
}

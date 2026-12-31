package com.omnimonitor.app.feature.lockout

import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OwnerSessionConcurrencyTest {
    private val pool = Executors.newFixedThreadPool(8)

    @Before
    fun setUp() = OwnerSession.clear()

    @After
    fun tearDown() {
        pool.shutdownNow()
        OwnerSession.clear()
    }

    private fun <T> together(threads: Int, work: (Int) -> T): List<T> {
        val start = CyclicBarrier(threads)
        return List(threads) { n -> pool.submit(Callable { start.await(); work(n) }) }.map { it.get() }
    }

    @Test
    fun readersNeverSeeMoreThanOneFullSession() {
        val seen = together(8) { n ->
            (0 until 20_000).map { i ->
                when {
                    n == 0 -> { OwnerSession.open(1_000L + i); 0L }
                    n == 1 -> { OwnerSession.clear(); 0L }
                    else -> OwnerSession.remainingMs(1_000L + i)
                }
            }.let { it.min() to it.max() }
        }
        assertTrue(seen.toString(), seen.all { (min, max) -> min >= 0L && max <= OwnerSession.TTL_MS })
    }

    @Test
    fun onceEverybodyHasLeft_noSessionIsLeftOpen() {
        repeat(500) {
            OwnerSession.open(1_000L)
            OwnerSession.keepThroughPicker()
            // The picker's answer and the lock button race. The lock has to win.
            together(2) { n -> if (n == 0) OwnerSession.onPickerResult() else OwnerSession.clear() }
            assertFalse(OwnerSession.isActive(1_001L))
            OwnerSession.open(1_000L)
            OwnerSession.onHostStopped(isChangingConfigurations = false)
            assertFalse("a cleared picker flag must not keep the next session", OwnerSession.isActive(1_001L))
        }
    }

    @Test
    fun manyUnlocksAtOnce_giveOneSessionThatStillEnds() {
        together(8) { n -> OwnerSession.open(1_000L + n) }
        val end = OwnerSession.expiresAtElapsedMs.value
        assertTrue(end - OwnerSession.TTL_MS in 1_000L..1_007L)
        assertEquals(0L, OwnerSession.remainingMs(end))
    }
}

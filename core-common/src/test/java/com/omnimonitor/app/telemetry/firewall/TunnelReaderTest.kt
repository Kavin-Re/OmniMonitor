package com.omnimonitor.app.telemetry.firewall

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TunnelReaderTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val open = AtomicInteger()
    private val mostOpen = AtomicInteger()
    private val reading = AtomicInteger()
    private val closedWhileReading = AtomicInteger()

    @After
    fun tearDown() = scope.cancel()

    /** Blocks like a poll on a descriptor: cancelling the coroutine does not end it, only [wake] does. */
    private inner class FakeSession : TunnelSession {
        private val woken = CountDownLatch(1)
        @Volatile private var active = false

        init {
            mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf)
        }

        override suspend fun read() {
            active = true
            reading.incrementAndGet()
            woken.await()
            Thread.sleep(1)
            reading.decrementAndGet()
            active = false
        }

        override fun wake() = woken.countDown()

        override fun close() {
            if (active) closedWhileReading.incrementAndGet()
            open.decrementAndGet()
        }
    }

    private fun waitFor(count: Int) {
        val end = System.nanoTime() + 2_000_000_000L
        while (reading.get() != count && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(count, reading.get())
    }

    @Test
    fun manyRebuildsAtOnce_leaveOneReader() = runBlocking {
        val reader = TunnelReader(scope)
        List(200) { scope.launch { reader.replace { FakeSession() } } }.joinAll()
        waitFor(1)
        assertEquals("a tunnel was opened before the last one closed", 1, mostOpen.get())
        assertEquals("descriptors were closed under a reader", 0, closedWhileReading.get())
        reader.stop()
        assertEquals(0, reading.get())
        assertEquals(0, open.get())
    }

    @Test
    fun aRebuildWithNothingToOpen_stopsTheReader() = runBlocking {
        val reader = TunnelReader(scope)
        reader.replace { FakeSession() }
        waitFor(1)
        reader.replace { null }
        assertEquals(0, reading.get())
        assertEquals(0, open.get())
        reader.stop()
    }

    @Test
    fun aStartThatWaitedUntilAfterTheStop_opensNothing() {
        val config = FirewallConfig(enabled = false, blockedPackages = setOf("a.game"), dnsSinkholeMode = true)
        assertEquals(TunnelPlan.Off, TunnelPlan.of(config, "me") { true })
    }

    private fun lookup(name: String) = FirewallPacketLog(
        0, "UDP", "10.0.0.1", 53, name, DnsBlocklist.isTrackerDomain(name), isGamingDomainMatch = name == "poki.com"
    )

    @Test
    fun trackers_areRefusedOnlyWithTheirOwnSwitch() {
        val tracker = lookup("graph.facebook.com")
        assertEquals(DnsVerdict.FORWARD, DnsVerdict.of(tracker, blockTrackers = false, dropAll = false))
        assertEquals(DnsVerdict.REFUSE, DnsVerdict.of(tracker, blockTrackers = true, dropAll = false))
        assertEquals(DnsVerdict.REFUSE, DnsVerdict.of(lookup("poki.com"), blockTrackers = false, dropAll = false))
    }

    @Test
    fun whileAppsAreBlocked_nothingLeavesTheTunnel() {
        for (trackers in listOf(true, false)) {
            assertEquals(DnsVerdict.DROP, DnsVerdict.of(lookup("example.com"), trackers, dropAll = true))
            assertEquals(DnsVerdict.REFUSE, DnsVerdict.of(lookup("poki.com"), trackers, dropAll = true))
            assertFalse(DnsVerdict.of(lookup("graph.facebook.com"), trackers, dropAll = true) == DnsVerdict.FORWARD)
        }
    }
}

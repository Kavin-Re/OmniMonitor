package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G-20: nothing runs fast while nothing can change. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RelayAndParentTickTest {
    @get:Rule val state = GuardStateRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val minute = 60_000L
    private val done = RelayResult.Done(emptyList())

    // Parent Mode

    @Test
    fun parentModeTicksSlowly_andExactlyAtItsEnd() {
        fun delayAt(elapsed: Long, woken: Boolean = true) = GameLockoutCoordinator.nextTickDelayMs(context, woken, elapsed)
        ParentModeManager.startParentMode(context, 1_000L)
        // A game is open, as far as the coordinator knows after a reset. With Parent Mode that does not matter.
        assertEquals(GameLockoutCoordinator.PARENT_MODE_TICK_MS, delayAt(2_000L))
        assertEquals("nothing wakes the loop", GameLockoutCoordinator.FAST_TICK_MS, delayAt(2_000L, woken = false))
        val end = 1_000L + ParentModeManager.MAX_DURATION_MS
        assertEquals(4_000L, delayAt(end - 4_000L))
        assertTrue(ParentModeManager.isActive(context, end - 1))
        assertEquals(1L, delayAt(end - 1))
        assertFalse(ParentModeManager.isActive(context, end))
    }

    // Waiting after a refusal

    @Test
    fun aRefusedRelayIsAskedLessAndLess_byEveryCaller() {
        var now = 0L
        RelayLimits.clock = { now }
        RelayLimits.random = { 0.0 }
        assertEquals(30_000L, RelayLimits.onRefused(0).retryAfterMs)
        assertEquals(60_000L, RelayLimits.onRefused(0).retryAfterMs)
        repeat(6) { RelayLimits.onRefused(0) }
        assertEquals(15 * minute, RelayLimits.onRefused(0).retryAfterMs)
        assertEquals("the relay knows better", 20 * minute, RelayLimits.onRefused(20 * minute).retryAfterMs)
        assertEquals(60 * minute, RelayLimits.onRefused(24 * 60 * minute).retryAfterMs)
        RelayLimits.random = { 1.0 }
        assertEquals(15 * minute * 5 / 4, RelayLimits.onRefused(0).retryAfterMs)
        now += 15 * minute * 5 / 4
        assertEquals(0L, RelayLimits.waitMs())
        RelayLimits.onAccepted()
        RelayLimits.random = { 0.0 }
        assertEquals(30_000L, RelayLimits.onRefused(0).retryAfterMs)
    }

    @Test
    fun retryAfterMayBeSecondsOrADate() {
        assertEquals(120_000L, RemoteRelayClient.retryAfterMs(" 120 ", 0))
        assertEquals(5_000L, RemoteRelayClient.retryAfterMs("Thu, 01 Jan 1970 00:00:10 GMT", 5_000))
        assertEquals(0L, RemoteRelayClient.retryAfterMs(null, 0))
        assertEquals(0L, RemoteRelayClient.retryAfterMs("soon", 0))
    }

    private fun withRelay(block: suspend (MockWebServer) -> Unit) = MockWebServer().use { server ->
        server.start()
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(SECRET))
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        RemoteRelayClient.setEnabled(context, true)
        context.getSharedPreferences("omni_remote_relay", Context.MODE_PRIVATE).edit()
            .putString("base_url", server.url("").toString().removeSuffix("/")).commit()
        runBlocking { block(server) }
    }

    @Test
    fun a429StopsEveryCallUntilTheTimeIsOver() = withRelay { server ->
        var now = 0L
        RelayLimits.clock = { now }
        RelayLimits.random = { 0.0 }
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "90"))
        assertEquals(RelayResult.RateLimited(90_000L), RemoteRelayClient.pollTokens(context))
        now = 30_000L
        assertEquals(RelayResult.RateLimited(60_000L), FamilyInbox.syncWithRelay(context))
        assertEquals(RelayResult.RateLimited(60_000L), RemoteRelayClient.pushToken(context, "OMNI_X"))
        assertEquals(RelayResult.RateLimited(60_000L), RemoteRelayClient.listen(context) {})
        assertEquals(1, server.requestCount)
        now = 90_000L
        server.enqueue(MockResponse().setBody(RemoteRelayClient.encryptPayload(SECRET, "hello") + "\n"))
        assertEquals(RelayResult.Done(listOf("hello")), RemoteRelayClient.pollTokens(context))
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(RelayResult.Failed, RemoteRelayClient.pollTokens(context))
    }

    @Test
    fun anOpenConnectionDelivers_andClosesWhenItIsNoLongerWanted() = withRelay { server ->
        val message = RemoteRelayClient.encryptPayload(SECRET, "lock now")
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "event: open\ndata: {\"time\":1800000000,\"event\":\"open\"}\n\n" +
                    "data: {\"time\":1800000060,\"event\":\"message\",\"message\":\"$message\"}\n\n" +
                    "event: keepalive\ndata: {\"time\":1800000105,\"event\":\"keepalive\"}\n\n"
            ).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
        )
        val heard = mutableListOf<String>()
        RemoteRelayClient.listen(context) { heard += it }
        assertEquals(listOf("lock now"), heard)
        assertTrue(server.takeRequest().path!!.endsWith("/sse?since=12h"))

        // A stream without a length, like the real one. The relay says nothing. Reading blocks, and still the call has to end when the screen goes off.
        server.enqueue(
            MockResponse().setBody("data: {}\n\n" + "x".repeat(50_000)).removeHeader("Content-Length").throttleBody(10, 2, TimeUnit.SECONDS)
        )
        val listening = launchIo { RemoteRelayClient.listen(context) {} }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.path!!.endsWith("/sse?since=${1_800_000_105 - 120}"))
        withTimeout(5_000) { listening.cancelAndJoin() }
    }

    @Test
    fun aConnectionCanBeEndedAtAnyMoment_alsoWhileItOpens() = withRelay { server ->
        repeat(60) { n ->
            server.enqueue(MockResponse().setBody("data: {}\n\n" + "x".repeat(50_000)).removeHeader("Content-Length").throttleBody(10, 2, TimeUnit.SECONDS))
            var failure: Throwable? = null
            val listening = launchIo {
                try { RemoteRelayClient.listen(context) {} } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failure = e }
            }
            Thread.sleep(n / 10L)
            withTimeout(5_000) { listening.cancelAndJoin() }
            assertEquals(null, failure)
        }
    }

    private fun launchIo(block: suspend () -> Unit) = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { block() }

    // The rhythm

    private class Relay(var channel: String? = "a") {
        val polls = mutableListOf<Long>()
        var listens = 0
        var stopped = 0
        var pushes = 0
        var answer: RelayResult = RelayResult.Done(emptyList())
        var drop = CompletableDeferred<RelayResult>()
    }

    private fun kotlinx.coroutines.test.TestScope.start(relay: Relay, screen: MutableStateFlow<Boolean>) = backgroundScope.launch {
        RelayLoop(
            screen,
            sync = { relay.polls += currentTime; relay.answer },
            listen = {
                relay.listens++
                try { relay.drop.await() } catch (e: kotlinx.coroutines.CancellationException) { relay.stopped++; throw e }
            },
            push = { relay.pushes++; done },
            channel = { relay.channel }
        ).run()
    }

    @Test
    fun darkScreen_everyFiveMinutes_andAtOnceWhenItComesOn() = runTest {
        val relay = Relay()
        val screen = MutableStateFlow(false)
        start(relay, screen)
        advanceTimeBy(12 * minute)
        assertEquals(listOf(0L, 5 * minute, 10 * minute), relay.polls)
        assertEquals(0, relay.listens)
        screen.value = true
        runCurrent()
        assertEquals("one look when the screen comes on", 12 * minute, relay.polls.last())
        assertEquals(4, relay.polls.size)
        assertEquals(1, relay.listens)
        advanceTimeBy(60 * minute)
        assertEquals("the connection replaces the looks", 4, relay.polls.size)
        assertTrue(relay.pushes > 200)
        screen.value = false
        runCurrent()
        assertEquals(1, relay.stopped)
        val pushes = relay.pushes
        advanceTimeBy(4 * minute)
        assertEquals(pushes, relay.pushes)
    }

    @Test
    fun aRefusal_isWaitedOut_alsoWhenTheScreenComesOn() = runTest {
        val relay = Relay().apply { answer = RelayResult.RateLimited(7 * minute) }
        val screen = MutableStateFlow(false)
        start(relay, screen)
        advanceTimeBy(minute)
        screen.value = true
        advanceTimeBy(5 * minute)
        assertEquals(listOf(0L), relay.polls)
        advanceTimeBy(minute + 1)
        assertEquals(listOf(0L, 7 * minute), relay.polls)
    }

    @Test
    fun aRelayThatKeepsHangingUp_isNotAskedFasterAndFaster() = runTest {
        val relay = Relay().apply { drop.complete(RelayResult.Failed) }
        start(relay, MutableStateFlow(true))
        advanceTimeBy(8 * minute)
        assertEquals(listOf(0L, 15_000L, 45_000L, 105_000L, 225_000L, 465_000L), relay.polls)
    }

    @Test
    fun anotherPairing_opensAnotherConnection() = runTest {
        val relay = Relay()
        start(relay, MutableStateFlow(true))
        advanceTimeBy(20_000)
        relay.channel = "b"
        advanceTimeBy(RelayLoop.PUSH_CHECK_MS)
        assertEquals(2, relay.listens)
        relay.channel = null
        advanceTimeBy(10 * minute)
        assertEquals(2, relay.listens)
    }

    private companion object {
        val SECRET = "01234567890123456789".toByteArray()
    }
}

package com.omnimonitor.app.core.usage

import android.app.Application
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageEventStreamTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    private fun opened(at: Long, pkg: String = "game", page: String = "Main") = UsageTransition(pkg, page, Event.ACTIVITY_RESUMED, at)
    private fun left(at: Long, pkg: String = "game", page: String = "Main") = UsageTransition(pkg, page, Event.ACTIVITY_PAUSED, at)
    private fun phone(at: Long, type: Int) = UsageTransition("android", "", type, at)

    private fun use(vararg events: UsageTransition, from: Long = 1_000, to: Long = 2_000) =
        UsageEventStream.sessions(events.toList(), from, to).groupBy { it.packageName }.mapValues { (_, s) -> s.sumOf { it.durationMs } }

    @Test
    fun onlyTheTimeInThePeriodCounts() {
        assertEquals(mapOf("game" to 200L, "home" to 800L), use(opened(500), left(1_200), opened(1_200, "home")))
        assertEquals("open since before the first event", 300L, use(left(1_300), opened(1_300, "home"))["game"])
        assertEquals("still open", mapOf("game" to 100L), use(opened(1_900)))
        assertEquals(null, use(opened(100), left(900), opened(900, "home"))["game"])
    }

    @Test
    fun anotherPageOfTheSameAppIsNoBreak() {
        val events = arrayOf(opened(1_100), left(1_200), opened(1_201, page = "Second"), left(1_400, page = "Second"), opened(1_400, "home"))
        assertEquals(300L, use(*events)["game"])
        assertEquals(1, UsageEventStream.sessions(events.toList(), 1_000, 2_000).count { it.packageName == "game" })
    }

    @Test
    fun bothHalvesOfASplitScreenCount() =
        assertEquals(mapOf("game" to 300L, "video" to 200L), use(opened(1_100), opened(1_200, "video"), phone(1_400, Event.SCREEN_NON_INTERACTIVE)))

    @Test
    fun screenOffLockAndShutdownEndEverything() {
        for (type in listOf(Event.SCREEN_NON_INTERACTIVE, Event.KEYGUARD_SHOWN, Event.DEVICE_SHUTDOWN)) {
            // The pause comes after the screen went off, as on a phone.
            assertEquals(mapOf("game" to 100L), use(opened(1_100), phone(1_200, type), left(1_800)))
            assertEquals("open since before", mapOf("game" to 200L), use(phone(1_200, type), left(1_210)))
        }
    }

    @Test
    fun aMissingPauseEndsWhenAnotherAppOpensOrThePhoneRestarts() {
        assertEquals(50L, use(opened(1_200), opened(1_250, page = "Second"), phone(1_900, Event.DEVICE_STARTUP))["game"])
        // Split screen without a pause: the first app stays until the screen goes off, as in OmniGuard's limits.
        assertEquals(400L, use(opened(1_100), opened(1_300, "video"), phone(1_500, Event.SCREEN_NON_INTERACTIVE))["game"])
    }

    @Test
    fun midnightSplitsASession_withoutLosingAMinute() {
        val events = arrayOf(opened(1_500), left(2_700), opened(2_700, "home"))
        assertEquals(500L, use(*events, from = 1_000, to = 2_000)["game"])
        assertEquals(700L, use(*events, from = 2_000, to = 3_000)["game"])
        assertEquals(1_200L, use(*events, from = 1_000, to = 3_000)["game"])
    }

    @Test
    fun theSessionsAreWhatTheLimitsSee() {
        val events = listOf(
            opened(1_010), left(1_100), opened(1_105, "dialog"), left(1_150, "dialog"), opened(1_150), opened(1_300, "video"),
            left(1_420), opened(1_500, "home"), left(1_500, "video"), phone(1_700, Event.KEYGUARD_SHOWN), opened(1_800)
        )
        val sessions = UsageEventStream.sessions(events, 1_000, 2_000).toList()
        for (at in 1_000L until 2_000L) {
            val limits = events.filter { it.timestampMs <= at }.fold(VisibleAppsState(), VisibleAppsState::after).visible
            assertEquals("at $at", limits, sessions.filter { at in it.startMs until it.endMs }.map { it.packageName }.toSet())
        }
    }

    @Test
    fun androidsEventsAreReadInOrderAndOnce() {
        val shadow = shadowOf(context.getSystemService(UsageStatsManager::class.java))
        fun add(pkg: String, type: Int, at: Long) = shadow.addEvent(
            ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass("Main").setEventType(type).setTimeStamp(at).build()
        )
        val now = System.currentTimeMillis()
        assertNull(UsageEventStream.foregroundAt(context, now))
        add("game", Event.ACTIVITY_RESUMED, now - 5_000)
        add("game", Event.USER_INTERACTION, now - 4_000)
        assertEquals(1, UsageEventStream.read(context, now - 10_000, now)!!.size)
        assertEquals("game", UsageEventStream.foregroundAt(context, now))
        assertEquals(5_000L, UsageEventStream.sessions(context, now - 10_000, now).single().durationMs)
        add("android", Event.SCREEN_NON_INTERACTIVE, now - 1_000)
        assertNull(UsageEventStream.foregroundAt(context, now))
    }
}

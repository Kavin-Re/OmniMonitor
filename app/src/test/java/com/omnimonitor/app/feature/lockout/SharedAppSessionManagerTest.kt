package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SharedAppSessionManagerTest {
    @Before
    fun resetState() {
        SharedAppSessionManager.endAdultSession(null)
    }

    @Test
    fun isSharedTarget_identifiesYoutubeSpotifyAndBrowserYoutubeOnly() {
        assertTrue(SharedAppSessionManager.isSharedTarget("com.google.android.youtube"))
        assertTrue(SharedAppSessionManager.isSharedTarget("com.spotify.music"))
        assertTrue(SharedAppSessionManager.isSharedTarget("webgame:youtube.com"))
        assertTrue(SharedAppSessionManager.isSharedTarget("webgame:m.youtube.com"))
        assertTrue(SharedAppSessionManager.isSharedTarget("webgame:youtu.be"))
        assertFalse(SharedAppSessionManager.isSharedTarget("com.android.chrome"))
        assertFalse(SharedAppSessionManager.isSharedTarget("com.whatsapp"))
    }

    @Test
    fun urlBarWatcher_detectsBrowserYoutubeWithoutBlockingOtherSites() {
        val yt = UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "https://m.youtube.com/watch?v=123", elapsedMs = 100L)
        assertNotNull(yt)
        assertEquals("m.youtube.com", yt?.matchedDomain)

        val search = UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "https://www.google.com/search?q=math", elapsedMs = 200L)
        assertNull(search)
    }

    @Test
    fun chooserAndStickyChildSession_resetOnLeaveOrScreenOff() {
        val pkg = "com.google.android.youtube"
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 1000L)
        )

        SharedAppSessionManager.startChildCountedSession(pkg)
        assertEquals(
            SharedGateDecision.ALLOW_CHILD_COUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 2000L)
        )

        // System/self overlay does not clear session
        SharedAppSessionManager.onForegroundChanged(null, setOf("com.omnimonitor.app"), nowElapsedMs = 2500L)
        assertEquals(
            SharedGateDecision.ALLOW_CHILD_COUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 2600L)
        )

        // Leaving app resets sticky child session -> next open prompts chooser again
        SharedAppSessionManager.onForegroundChanged(null, setOf("com.android.launcher"), nowElapsedMs = 3000L)
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 3100L)
        )

        // At 0m budget, chooser locks Continue
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 0L, false, 4000L)
        )
    }

    @Test
    fun adultSession_untilCloseUntilLockAndTimedPresets_returnToChooserWhenEnded() {
        val pkg = "com.spotify.music"

        // 1. Until I Close
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.UNTIL_CLOSE, nowElapsedMs = 1_000L)
        assertEquals(
            SharedGateDecision.ALLOW_ADULT_UNCOUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 0L, false, 2_000L)
        )
        assertTrue(SharedAppSessionManager.onForegroundChanged(null, setOf("com.whatsapp"), nowElapsedMs = 3_000L))
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 0L, false, 3_500L)
        )

        // 2. Until I Lock
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.UNTIL_LOCK, nowElapsedMs = 4_000L)
        assertTrue(SharedAppSessionManager.onScreenOff(null))
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 5_000L)
        )

        // 3. 15m preset expires cleanly and never turns into child session
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.MIN_15, nowElapsedMs = 10_000L)
        assertEquals(
            SharedGateDecision.ALLOW_ADULT_UNCOUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 10_000L + 14 * 60_000L)
        )
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 10_000L + 15 * 60_000L)
        )
    }
}

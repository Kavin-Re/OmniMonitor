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
    fun chooserAndStickyChildSession_respectBriefSwitchGraceAndScreenOff() {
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

        // IME / SystemUI transient overlays do not clear or start leave timer
        SharedAppSessionManager.onForegroundChanged(null, setOf("com.google.android.inputmethod.latin"), nowElapsedMs = 2500L)
        assertEquals(
            SharedGateDecision.ALLOW_CHILD_COUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 40_000L)
        )

        // Brief switch (< 30s) keeps sticky child session alive
        SharedAppSessionManager.onForegroundChanged(null, setOf("com.android.launcher"), nowElapsedMs = 50_000L)
        assertEquals(
            SharedGateDecision.ALLOW_CHILD_COUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 65_000L)
        )

        // Leaving >= 30s resets sticky child session -> next open prompts chooser again
        SharedAppSessionManager.onForegroundChanged(null, setOf("com.android.launcher"), nowElapsedMs = 80_000L)
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 30 * 60_000L, false, 81_000L)
        )

        // At 0m budget, chooser locks Continue
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 0L, false, 82_000L)
        )
    }

    @Test
    fun browserYoutubeUntilClose_staysAliveWhileBrowserShowsYoutubeAndEndsAfter30sGrace() {
        val webTarget = "webgame:youtube.com"
        SharedAppSessionManager.startAdultSession(null, webTarget, AdultSessionDuration.UNTIL_CLOSE, nowElapsedMs = 1_000L)

        // Browser visible + activeWebTarget matches YouTube -> stays alive
        assertFalse(
            SharedAppSessionManager.onForegroundChanged(
                context = null,
                visiblePackages = setOf("com.android.chrome"),
                nowElapsedMs = 10_000L,
                activeWebTarget = "webgame:m.youtube.com"
            )
        )
        assertEquals(
            SharedGateDecision.ALLOW_ADULT_UNCOUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, webTarget, 0L, false, 10_500L)
        )

        // Navigate away from YouTube in browser -> 10s later still in 30s brief-switch grace
        assertFalse(
            SharedAppSessionManager.onForegroundChanged(
                context = null,
                visiblePackages = setOf("com.android.chrome"),
                nowElapsedMs = 20_000L,
                activeWebTarget = null
            )
        )
        assertFalse(
            SharedAppSessionManager.onForegroundChanged(
                context = null,
                visiblePackages = setOf("com.android.chrome"),
                nowElapsedMs = 35_000L,
                activeWebTarget = null
            )
        )

        // >= 30s away -> ends Adult Session and returns to chooser
        assertTrue(
            SharedAppSessionManager.onForegroundChanged(
                context = null,
                visiblePackages = setOf("com.android.chrome"),
                nowElapsedMs = 50_000L,
                activeWebTarget = null
            )
        )
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO,
            SharedAppSessionManager.evaluateSharedTarget(true, webTarget, 0L, false, 50_500L)
        )
    }

    @Test
    fun adultSession_endsOnScreenOff_whateverItsLength() {
        val pkg = "com.spotify.music"

        // The child may be the next to pick up the phone, so a timed session does not outlive the screen either.
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.MIN_15, nowElapsedMs = 10_000L)
        assertEquals(
            SharedGateDecision.ALLOW_ADULT_UNCOUNTED,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 20_000L)
        )
        assertTrue(SharedAppSessionManager.onScreenOff(null))
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 21_000L)
        )

        // With the screen on it ends after its 15 minutes.
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.MIN_15, nowElapsedMs = 10_000L)
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 10_000L + 15 * 60_000L)
        )

        // Until I Lock ends immediately on screen off
        SharedAppSessionManager.startAdultSession(null, pkg, AdultSessionDuration.UNTIL_LOCK, nowElapsedMs = 30_000L)
        assertTrue(SharedAppSessionManager.onScreenOff(null))
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(true, pkg, 15 * 60_000L, false, 31_000L)
        )
    }
}

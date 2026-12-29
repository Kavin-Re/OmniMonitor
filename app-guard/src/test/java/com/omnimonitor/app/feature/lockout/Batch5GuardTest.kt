package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch5GuardTest {

    @Test
    fun bleChunkCodecAndAssembler_roundTripMultiChunkFrame() {
        val payload = ByteArray(450) { (it % 127).toByte() }
        val chunks = BleChunkCodec.encodeChunks(payload, chunkPayloadSize = 180)
        assertEquals(3, chunks.size)

        val assembler = BleChunkAssembler()
        assertNull(assembler.offer(chunks[0]))
        assertNull(assembler.offer(chunks[2])) // out-of-order arrival supported
        val merged = assembler.offer(chunks[1])
        assertNotNull(merged)
        assertArrayEquals(payload, merged)
    }

    @Test
    fun urlBarWatcher_shouldInterceptRespectsSelfPackage() {
        val locked = setOf("com.omniguard.app", "com.example.game")
        assertFalse(
            UrlBarGamingWatcher.shouldInterceptPackage(
                pkg = "com.omniguard.app",
                lockedPackages = locked,
                drillMode = false,
                selfPackage = "com.omniguard.app"
            )
        )
        assertTrue(
            UrlBarGamingWatcher.shouldInterceptPackage(
                pkg = "com.example.game",
                lockedPackages = locked,
                drillMode = false,
                selfPackage = "com.omniguard.app"
            )
        )
    }

    @Test
    fun urlBarWatcher_inspectUrlTextKeepsFullscreenGraceUntilNavigatedOrExpired() {
        val first = UrlBarGamingWatcher.inspectUrlText(
            browserPackage = "com.android.chrome",
            text = "https://m.youtube.com/watch?v=123",
            elapsedMs = 10_000L
        )
        assertNotNull(first)

        // Blank/non-URL UI text within 15s (e.g. fullscreen search box) should NOT wipe active match
        assertNull(
            UrlBarGamingWatcher.inspectUrlText(
                browserPackage = "com.android.chrome",
                text = "Search or type",
                elapsedMs = 15_000L
            )
        )
        assertNotNull(UrlBarGamingWatcher.lastMatch.value)

        // Navigated non-gaming URL clears match immediately
        assertNull(
            UrlBarGamingWatcher.inspectUrlText(
                browserPackage = "com.android.chrome",
                text = "https://wikipedia.org/wiki/Kotlin",
                elapsedMs = 16_000L
            )
        )
        assertNull(UrlBarGamingWatcher.lastMatch.value)
    }

    @Test
    fun childModePolicy_protectsBothOmniGuardAndOmniMonitorSettingsPages() {
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.android.settings",
                "App info OmniGuard Uninstall Force stop"
            )
        )
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.sec.android.app.launcher",
                "OmniGuard Remove from Home Uninstall"
            )
        )
        assertFalse(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.sec.android.app.launcher",
                "Calculator Remove"
            )
        )
    }

    @Test
    fun resolveActivePackages_keepsPackageActiveWhenOlderActivityPausesAndIncludesSplitScreen() {
        val transitions = listOf(
            GameLockoutCoordinator.UsageTransition("com.google.android.youtube", "HomeActivity", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, 1_000L),
            GameLockoutCoordinator.UsageTransition("com.google.android.youtube", "PlayerActivity", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, 2_000L),
            GameLockoutCoordinator.UsageTransition("com.google.android.youtube", "HomeActivity", android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED, 2_100L),
            GameLockoutCoordinator.UsageTransition("com.android.calculator2", "CalcActivity", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, 3_000L)
        )
        val (latest, active) = GameLockoutCoordinator.resolveActivePackagesFromTransitions(
            transitions = transitions,
            interactiveWindowPackages = setOf("com.android.settings")
        )
        assertEquals("com.android.calculator2", latest)
        assertTrue("com.google.android.youtube" in active)
        assertTrue("com.android.calculator2" in active)
        assertTrue("com.android.settings" in active)
    }

    @Test
    fun urlBarWatcher_coversAdditionalOemAndPrivacyBrowsers() {
        val miMatch = UrlBarGamingWatcher.inspectUrlText(
            browserPackage = "com.mi.globalbrowser",
            text = "https://poki.com/en/g/subway-surfers",
            elapsedMs = 20_000L
        )
        assertNotNull(miMatch)
        assertEquals("poki.com", miMatch?.matchedDomain)

        val vivaldiMatch = UrlBarGamingWatcher.inspectUrlText(
            browserPackage = "com.vivaldi.browser",
            text = "https://youtu.be/dQw4w9WgXcQ",
            elapsedMs = 21_000L
        )
        assertNotNull(vivaldiMatch)
        assertEquals("youtu.be", vivaldiMatch?.matchedDomain)
    }
}

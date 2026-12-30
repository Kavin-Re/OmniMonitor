package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchHardeningFixesTest {

    @Test
    fun childModePolicy_blocksPrivateSpaceClearStorageAndOemSecurityCenters() {
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Private space"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Clear storage"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.miui.securitycenter", "Uninstall OmniGuard"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.oplus.safecenter", "Accessibility"))
        // Still allows OmniGuard's own notification settings
        assertFalse(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "OmniGuard Notifications"))
    }

    @Test
    fun resolveActivePackages_clearsOnScreenNonInteractiveAndKeyguard() {
        val transitions = listOf(
            GameLockoutCoordinator.UsageTransition(
                packageName = "com.google.android.youtube",
                className = "MainActivity",
                eventType = UsageEvents.Event.ACTIVITY_RESUMED,
                timestampMs = 1_000L
            ),
            GameLockoutCoordinator.UsageTransition(
                packageName = "",
                className = "",
                eventType = UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                timestampMs = 2_000L
            )
        )
        val (latest, active) = GameLockoutCoordinator.resolveActivePackagesFromTransitions(transitions)
        assertNull(latest)
        assertTrue(active.isEmpty())
    }

    @Test
    fun totpEngine_allowsClockRollbackResetWhenNetworkSynced() {
        val secret = "12345678901234567890".toByteArray()
        val futureStep = 1_000_000L
        val realTimeMs = 500_000L * 30_000L
        val code = TotpEngine.generateCodeForStep(secret, 500_000L)

        val blockedWithoutSync = TotpEngine.verifyWithGuards(
            secret = secret,
            candidateCode = code,
            nowUtcMs = realTimeMs,
            lastAcceptedStep = futureStep,
            failedAttempts = 0,
            lockoutUntilUtc = 0L,
            allowClockRollbackReset = false
        )
        assertTrue(blockedWithoutSync is TotpVerifyResult.ReplayRejected)

        val allowedWithSync = TotpEngine.verifyWithGuards(
            secret = secret,
            candidateCode = code,
            nowUtcMs = realTimeMs,
            lastAcceptedStep = futureStep,
            failedAttempts = 0,
            lockoutUntilUtc = 0L,
            allowClockRollbackReset = true
        )
        assertTrue(allowedWithSync is TotpVerifyResult.Accepted)
    }

    @Test
    fun guestVisitPackages_includePopularOssYoutubeClients() {
        assertTrue("InfinityLoop1309.NewPipeEnhanced" in GuestVisitManager.GUEST_YOUTUBE_PACKAGES)
        assertTrue("com.github.libretube" in GuestVisitManager.GUEST_YOUTUBE_PACKAGES)
        assertTrue("com.futo.platformplayer" in GuestVisitManager.GUEST_YOUTUBE_PACKAGES)
        assertTrue("app.revanced.android.apps.youtube.music" in GuestVisitManager.GUEST_YOUTUBE_PACKAGES)
    }

    @Test
    fun bleChunkAssembler_assemblesValidSingleChunkAndResetsCleanly() {
        val assembler = BleChunkAssembler()
        val payload = "hello-omni".toByteArray()
        val packet = ByteArray(2 + payload.size).apply {
            this[0] = 0
            this[1] = 1
            System.arraycopy(payload, 0, this, 2, payload.size)
        }
        val out = assembler.offer(packet)
        assertNotNull(out)
        assertEquals("hello-omni", String(out!!))
        assertFalse(assembler.isExpired(System.currentTimeMillis()))
    }

    @Test
    fun webProxyAndMirrors_matchYoutubeAndGamesWithoutFalseUrlClears() {
        assertEquals("youtube-nocookie.com", SharedAppSessionManager.matchesSharedWebDomain("https://www.youtube-nocookie.com/embed/abc"))
        assertEquals("yewtu.be", SharedAppSessionManager.matchesSharedWebDomain("https://yewtu.be/watch?v=123"))
        assertEquals("youtube.com", SharedAppSessionManager.matchesSharedWebDomain("https://youtube-com.translate.goog/watch?v=123"))
        assertEquals("poki.com", GamingDomainPack.matchesGamingDomain("https://poki-com.translate.goog/"))

        // Non-URL dotted toolbar strings must not clear an active browser match
        assertNotNull(UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "https://m.youtube.com/watch?v=1", elapsedMs = 1_000L))
        UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "v1.2", elapsedMs = 2_000L)
        assertNotNull(UrlBarGamingWatcher.lastMatch.value)
        // Actual navigation away clears the match
        UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "https://en.wikipedia.org/wiki/Android", elapsedMs = 3_000L)
        assertNull(UrlBarGamingWatcher.lastMatch.value)
    }

    @Test
    fun focusStreakExcludesIncompleteTodayAndCountsZeroUsageGapDays() {
        val usages = listOf(
            com.omnimonitor.app.core.database.entity.LockPoolUsageEntity(
                ruleId = "games_pool",
                cycleKey = "2026-12-30",
                packageName = "*",
                userSerial = 0,
                usedMs = 10 * 60_000L,
                saveGraceUsed = false,
                lastUpdatedUtc = 0L
            ),
            com.omnimonitor.app.core.database.entity.LockPoolUsageEntity(
                ruleId = "games_pool",
                cycleKey = "2026-12-29",
                packageName = "*",
                userSerial = 0,
                usedMs = 30 * 60_000L,
                saveGraceUsed = false,
                lastUpdatedUtc = 0L
            ),
            com.omnimonitor.app.core.database.entity.LockPoolUsageEntity(
                ruleId = "games_pool",
                cycleKey = "2026-12-27",
                packageName = "*",
                userSerial = 0,
                usedMs = 45 * 60_000L,
                saveGraceUsed = false,
                lastUpdatedUtc = 0L
            )
        )
        // 2026-12-30 is today (excluded); 2026-12-29 + missing 2026-12-28 (0m) + 2026-12-27 = 3-day streak.
        val summary = FocusStreakTracker.compute(usages, dailyBudgetMs = 60 * 60_000L, currentCycleKey = "2026-12-30")
        assertEquals(3, summary.streakDays)
        assertEquals(30L + 60L + 15L, summary.totalMinutesSaved)
    }

    @Test
    fun shareLinkUtilsBuildsWebSyncLink() {
        val url = ShareLinkUtils.buildWebSyncLink("OMNI1|PASS|games|15")
        assertTrue(url.startsWith("https://omniguard.app/sync?t="))
        assertTrue(url.contains("OMNI1"))
    }

    @Test
    fun sharedIntentionTimerExpiresChildSession() {
        SharedAppSessionManager.clearChildSession()
        SharedAppSessionManager.startChildCountedSession(
            targetKey = "com.google.android.youtube",
            intentionMinutes = 5,
            nowElapsedMs = 10_000L
        )
        // Before 5m expires, session stays active
        SharedAppSessionManager.onForegroundChanged(
            context = null,
            visiblePackages = setOf("com.google.android.youtube"),
            nowElapsedMs = 10_000L + 4 * 60_000L
        )
        assertEquals(
            SharedGateDecision.ALLOW_CHILD_COUNTED,
            SharedAppSessionManager.evaluateSharedTarget(
                sharedModeActive = true,
                targetKey = "com.google.android.youtube",
                remainingBudgetMs = 600_000L,
                isScheduledLock = false,
                nowElapsedMs = 10_000L + 4 * 60_000L
            )
        )
        // After 5m expires, session resets to chooser
        SharedAppSessionManager.onForegroundChanged(
            context = null,
            visiblePackages = setOf("com.google.android.youtube"),
            nowElapsedMs = 10_000L + 5 * 60_000L + 1_000L
        )
        assertEquals(
            SharedGateDecision.SHOW_CHOOSER,
            SharedAppSessionManager.evaluateSharedTarget(
                sharedModeActive = true,
                targetKey = "com.google.android.youtube",
                remainingBudgetMs = 600_000L,
                isScheduledLock = false,
                nowElapsedMs = 10_000L + 5 * 60_000L + 1_000L
            )
        )
    }
}

package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IdlePauseDetectorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        IdlePauseDetector.reset()
        IdlePauseDetector.setEnabled(context, true)
    }

    @Test
    fun disabledByDefault() {
        IdlePauseDetector.reset()
        context.getSharedPreferences("omnimonitor_guard_idle_pause", Context.MODE_PRIVATE)
            .edit().clear().commit()
        assertFalse(IdlePauseDetector.isEnabled(context))
    }

    @Test
    fun promptsAfterTwoMinutesOnlyWhenLiveSignalsExist() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)

        // Without live sensor reading, never prompts
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 150_000L, game, hasLiveAccessibility = true))

        // With live sensor reading but accessibility off, never prompts
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 1_000L)
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 150_000L, game, hasLiveAccessibility = false))

        // With both live signals after 2 minutes, prompts for 10s "Still playing?"
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 120_999L, game, hasLiveAccessibility = true))
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 120_000L) // The sensor is alive and the phone lies still.
        assertTrue(IdlePauseDetector.isIdlePromptDue(context, 121_000L, game, hasLiveAccessibility = true))
    }

    @Test
    fun stillPlayingSnoozesAndConfirmedIdlePauses() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 1_000L)

        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 120_000L) // The sensor is alive and the phone lies still.
        assertTrue(IdlePauseDetector.isIdlePromptDue(context, 121_000L, game, hasLiveAccessibility = true))
        IdlePauseDetector.snoozeAfterActiveConfirm(game, nowElapsedMs = 121_000L)
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, game))
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 500_000L, game, hasLiveAccessibility = true))

        // Once snooze expires and 2m passes, prompt fires again; confirming idle pauses counting
        val later = 121_000L + IdlePauseDetector.SNOOZE_AFTER_ACTIVE_CONFIRM_MS + IdlePauseDetector.IDLE_THRESHOLD_MS
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = later)
        assertTrue(
            IdlePauseDetector.isIdlePromptDue(
                context,
                later,
                game,
                hasLiveAccessibility = true
            )
        )
        IdlePauseDetector.markConfirmedIdle(game)
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, game))
    }

    @Test
    fun slowTiltOverOneSecondResetsMotionTimer() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 1_000L)

        // Small high-rate increments over 900ms accumulate > 0.35 against the 1s anchor
        IdlePauseDetector.recordMotion(0.15f, 0f, 9.8f, nowElapsedMs = 1_300L)
        IdlePauseDetector.recordMotion(0.30f, 0f, 9.8f, nowElapsedMs = 1_600L)
        IdlePauseDetector.recordMotion(0.45f, 0f, 9.8f, nowElapsedMs = 1_900L)

        IdlePauseDetector.recordMotion(0.45f, 0f, 9.8f, nowElapsedMs = 121_000L)
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 121_500L, game, hasLiveAccessibility = true))
        assertTrue(IdlePauseDetector.isIdlePromptDue(context, 121_900L, game, hasLiveAccessibility = true))
    }

    @Test
    fun onlyForegroundGameUiEventsResetIdleTimer() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 1_000L)

        // Background/other app UI event does NOT reset game's idle timer
        IdlePauseDetector.recordUiInteraction("com.other.app", nowElapsedMs = 100_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 120_000L) // The sensor is alive and the phone lies still.
        assertTrue(IdlePauseDetector.isIdlePromptDue(context, 121_000L, game, hasLiveAccessibility = true))

        // Active game's own UI event DOES reset it
        IdlePauseDetector.recordUiInteraction(game, nowElapsedMs = 100_000L)
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 121_000L, game, hasLiveAccessibility = true))
    }

    @Test
    fun excludesMediaVideoAndWebGames() {
        val excluded = listOf(
            "com.google.android.youtube",
            "com.spotify.music",
            "com.android.chrome",
            "org.schabi.newpipe",
            "com.netflix.mediaclient",
            "webgame:poki.com"
        )
        excluded.forEach { pkg ->
            assertTrue("Expected excluded: $pkg", IdlePauseDetector.isExcludedPackage(pkg))
            assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, pkg))
        }
    }

    @Test
    fun sessionEnforcementEnforcesBreakAndZeroBudgetWhileIdleAndPausesOnCall() {
        val rule = LockRuleEntity(
            ruleId = "rule-1",
            name = "Games",
            isPoolRule = true,
            dailyBudgetMs = 3_600_000L,
            maxSessionMs = 1_800_000L,
            cooldownMinutes = 15,
            gapForgivenessMs = 240_000L,
            zoneId = "UTC",
            resetHour = 4,
            rolloverEnabled = false,
            enabled = true,
            strictMode = false,
            updatedAtUtc = 1_000L
        )
        val usage = LockPoolUsageEntity(
            ruleId = "rule-1",
            cycleKey = "2027-01-01",
            packageName = "__POOL__",
            userSerial = 0,
            usedMs = 600_000L,
            saveGraceUsed = false,
            lastUpdatedUtc = 1_000L
        )

        // Normal idle pause
        val idleResult = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = usage,
                visiblePackages = setOf("com.example.game"),
                lockedMembers = setOf("com.example.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 120_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 5_000L,
                phoneLeftIdle = true
            )
        )
        assertTrue(idleResult.pauseCounting)
        assertEquals(EnforcementAction.NONE, idleResult.action)

        // Break/cooldown still locks while idle
        val breakIdle = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = usage,
                visiblePackages = setOf("com.example.game"),
                lockedMembers = setOf("com.example.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 120_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = true,
                deltaMs = 5_000L,
                phoneLeftIdle = true
            )
        )
        assertTrue(breakIdle.pauseCounting)
        assertEquals(EnforcementAction.LOCKED_SESSION_COOLDOWN, breakIdle.action)

        // 0m budget still locks while idle
        val zeroBudgetIdle = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule.copy(dailyBudgetMs = 0L),
                poolUsage = usage,
                visiblePackages = setOf("com.example.game"),
                lockedMembers = setOf("com.example.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 120_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 5_000L,
                phoneLeftIdle = true
            )
        )
        assertTrue(zeroBudgetIdle.pauseCounting)
        assertEquals(EnforcementAction.LOCKED_BUDGET_EXHAUSTED, zeroBudgetIdle.action)

        // Active call pauses counting
        val callPaused = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = usage,
                visiblePackages = setOf("com.example.game"),
                lockedMembers = setOf("com.example.game"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = 1,
                continuousSessionMs = 120_000L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 5_000L,
                callActive = true
            )
        )
        assertTrue(callPaused.pauseCounting)
        assertEquals(EnforcementAction.NONE, callPaused.action)
    }
}

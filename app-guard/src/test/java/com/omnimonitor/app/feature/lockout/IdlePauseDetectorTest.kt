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
    fun pausesAfterTwoMinutesWithoutMotionOrUiActivity() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)

        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 60_000L, game))
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 120_999L, game))
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))
    }

    @Test
    fun motionResetsIdleTimer() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, nowElapsedMs = 1_000L)

        // Small noise <= 0.35 m/s^2 does not reset idle timer
        IdlePauseDetector.recordMotion(0.05f, 0.05f, 9.8f, nowElapsedMs = 100_000L)
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))

        // Real movement > 0.35 m/s^2 resets motion timer, so phone is not idle
        IdlePauseDetector.recordMotion(1.2f, 0.4f, 9.8f, nowElapsedMs = 115_000L)
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 234_999L, game))
        // Still needs UI activity too — if UI was at 1_000L and motion was at 115_000L,
        // once 2m passes after motion, both are >= 2m idle.
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, 235_000L, game))
    }

    @Test
    fun uiInteractionResetsIdleTimer() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        IdlePauseDetector.recordUiInteraction(nowElapsedMs = 100_000L)

        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 219_999L, game))
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, 220_000L, game))
    }

    @Test
    fun excludesMediaAndBrowsersFromIdlePause() {
        val youtube = "com.google.android.youtube"
        val spotify = "com.spotify.music"
        val chrome = "com.android.chrome"

        assertTrue(IdlePauseDetector.isExcludedPackage(youtube))
        assertTrue(IdlePauseDetector.isExcludedPackage(spotify))
        assertTrue(IdlePauseDetector.isExcludedPackage(chrome))

        IdlePauseDetector.setForegroundGame(context, youtube, nowElapsedMs = 1_000L)
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 500_000L, youtube))
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 500_000L, spotify))
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 500_000L, chrome))
    }

    @Test
    fun toggleOffDisablesIdlePause() {
        val game = "com.example.game"
        IdlePauseDetector.setForegroundGame(context, game, nowElapsedMs = 1_000L)
        assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))

        IdlePauseDetector.setEnabled(context, false)
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, 121_000L, game))
    }

    @Test
    fun sessionEnforcementPausesCountingWhenPhoneLeftIdle() {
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
        val result = SessionEnforcementEngine.evaluateTick(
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
        assertTrue(result.pauseCounting)
        assertEquals(EnforcementAction.NONE, result.action)
    }
}

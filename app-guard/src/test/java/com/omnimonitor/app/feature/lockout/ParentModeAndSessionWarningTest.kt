package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ParentModeAndSessionWarningTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        ParentModeManager.endParentMode(context)
        SharedAppSessionManager.endAdultSession(context)
    }

    @After
    fun tearDown() {
        ParentModeManager.endParentMode(context)
        SharedAppSessionManager.endAdultSession(context)
    }

    @Test
    fun parentMode_endsImmediatelyWhenPhoneLocks_evenWithinGrace() {
        ParentModeManager.startParentMode(context, nowElapsedMs = 1_000L)
        assertTrue(ParentModeManager.isActive(context, 1_000L))

        // Screen off without lock survives inside 20s grace.
        assertTrue(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 5_000L,
                isInteractive = false,
                isKeyguardLocked = false,
                visiblePackages = emptySet()
            )
        )
        // Phone locks at 6s -> ends immediately.
        assertFalse(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 6_000L,
                isInteractive = false,
                isKeyguardLocked = true,
                visiblePackages = emptySet()
            )
        )
        assertFalse(ParentModeManager.isActive(context, 6_000L))
    }

    @Test
    fun parentMode_endsAfter20sScreenOff_andSurvivesBriefScreenOff() {
        ParentModeManager.startParentMode(context, nowElapsedMs = 1_000L)

        assertTrue(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 10_000L,
                isInteractive = false,
                isKeyguardLocked = false,
                visiblePackages = emptySet()
            )
        )
        // Screen turns back on within 20s -> still active.
        assertTrue(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 20_000L,
                isInteractive = true,
                isKeyguardLocked = false,
                visiblePackages = setOf("com.google.android.youtube")
            )
        )
        // Now screen stays off >= 20s -> ends.
        assertTrue(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 25_000L,
                isInteractive = false,
                isKeyguardLocked = false,
                visiblePackages = emptySet()
            )
        )
        assertFalse(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 45_000L,
                isInteractive = false,
                isKeyguardLocked = false,
                visiblePackages = emptySet()
            )
        )
    }

    @Test
    fun parentMode_endsAfter2mIdleOnLauncher_and60mCap() {
        val launchers = setOf("com.motorola.launcher3")
        ParentModeManager.startParentMode(context, nowElapsedMs = 1_000L)

        assertTrue(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 10_000L,
                isInteractive = true,
                isKeyguardLocked = false,
                visiblePackages = launchers,
                launcherPackages = launchers
            )
        )
        assertFalse(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 10_000L + ParentModeManager.HOME_IDLE_TIMEOUT_MS,
                isInteractive = true,
                isKeyguardLocked = false,
                visiblePackages = launchers,
                launcherPackages = launchers
            )
        )

        // 60m hard cap.
        ParentModeManager.startParentMode(context, nowElapsedMs = 1_000L)
        assertFalse(
            ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = 1_000L + ParentModeManager.MAX_DURATION_MS,
                isInteractive = true,
                isKeyguardLocked = false,
                visiblePackages = setOf("com.google.android.youtube"),
                launcherPackages = launchers
            )
        )
    }

    @Test
    fun childSharesFingerprint_defaultsToSharedFlavor_andPersistsToggle() {
        assertEquals(BuildConfig.SHARED_PHONE_ONLY, ParentModeManager.isChildSharesFingerprint(context))
        ParentModeManager.setChildSharesFingerprint(context, false)
        assertFalse(ParentModeManager.isChildSharesFingerprint(context))
        ParentModeManager.setChildSharesFingerprint(context, true)
        assertTrue(ParentModeManager.isChildSharesFingerprint(context))
    }

    @Test
    fun adultSession_alwaysEndsOnScreenOff_evenWhenTimed() {
        SharedAppSessionManager.startAdultSession(
            context = context,
            targetKey = "com.google.android.youtube",
            duration = AdultSessionDuration.MIN_30,
            nowElapsedMs = 1_000L
        )
        assertTrue(SharedAppSessionManager.onScreenOff(context))
        assertNull(SharedAppSessionManager.getActiveAdultSession(context, 2_000L))
    }

    @Test
    fun sessionLimit_emits5mAnd1mWarningsBeforeLock() {
        val rule = LockRuleEntity(
            ruleId = "games",
            name = "Games",
            isPoolRule = true,
            dailyBudgetMs = 60L * 60_000L,
            maxSessionMs = 30L * 60_000L,
            cooldownMinutes = 15,
            gapForgivenessMs = 90_000L,
            zoneId = "UTC",
            resetHour = 5,
            rolloverEnabled = false,
            enabled = true,
            strictMode = false,
            updatedAtUtc = 0L
        )
        val usage = LockPoolUsageEntity(
            ruleId = "games",
            cycleKey = "2026-12-31",
            packageName = "*",
            userSerial = -1,
            usedMs = 10L * 60_000L,
            saveGraceUsed = false,
            lastUpdatedUtc = 0L
        )
        val fiveMin = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = usage,
                visiblePackages = setOf("com.game.test"),
                lockedMembers = setOf("com.game.test"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 25L * 60_000L,
                gapSinceLastActiveMs = 1_500L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.WARNING_5M, fiveMin.action)
        assertEquals(5, fiveMin.warningMinutesLeft)
        assertTrue(fiveMin.isSessionWarning)

        val oneMin = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = usage,
                visiblePackages = setOf("com.game.test"),
                lockedMembers = setOf("com.game.test"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 29L * 60_000L,
                gapSinceLastActiveMs = 1_500L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.WARNING_1M, oneMin.action)
        assertEquals(1, oneMin.warningMinutesLeft)
        assertTrue(oneMin.isSessionWarning)
    }
}

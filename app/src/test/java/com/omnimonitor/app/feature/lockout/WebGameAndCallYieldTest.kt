package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.telephony.TelephonyManager
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebGameAndCallYieldTest {
    @Test
    fun urlBarWatcher_feedsWebGameIntoGamesPoolWithoutLockingChrome() {
        val obs = UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "https://poki.com/en/g/subway-surfers")
        assertNotNull(obs)
        val tag = "webgame:${obs!!.matchedDomain}"

        val rule = LockRuleEntity("games", "Games", true, 3_600_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L)
        val exhausted = LockPoolUsageEntity("games", "2026-12-24_H4_UTC", "*", -1, 3_600_000L, saveGraceUsed = true, 1000L)
        val res = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule,
                poolUsage = exhausted,
                visiblePackages = setOf("com.android.chrome", tag),
                lockedMembers = setOf(tag),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 1_000L
            )
        )
        assertEquals(EnforcementAction.LOCKED_BUDGET_EXHAUSTED, res.action)
        assertEquals(tag, res.triggeringPackage)
        assertTrue(ProtectedPackageGuard.shouldYieldOverlayForCallState(TelephonyManager.CALL_STATE_RINGING))
    }
}

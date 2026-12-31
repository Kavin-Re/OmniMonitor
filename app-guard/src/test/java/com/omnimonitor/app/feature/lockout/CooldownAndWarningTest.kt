package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockRuleEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CooldownAndWarningTest {
    @Test
    fun cooldownPersistsToDao_andDndWarningIsDeduplicated() = runBlocking {
        val dao = FakeLockDao()
        val rule = LockRuleEntity("games", "Games", true, 3_600_000L, 1_800_000L, 15, 240_000L, "UTC", 4, false, true, false, 1000L)
        GameLockoutCoordinator.persistCooldownTimer(dao, rule, nowUtc = 10_000L, nowElapsed = 500L)

        val timer = dao.getTimer("games:COOLDOWN")
        assertTrue(timer != null && timer.active && timer.expiresAtUtc == 10_000L + 15 * 60_000L)
        assertEquals("SESSION_COOLDOWN_STARTED", dao.events.last().eventType)

        val first = GameLockoutCoordinator.dispatchWarningOnce(
            context = null, dao = dao, nm = null, ruleId = "games", cycleKey = "c1",
            packageName = "com.game", minutesLeft = 5, suppressedByDnd = true, nowUtc = 20_000L, nowElapsed = 600L
        )
        val duplicate = GameLockoutCoordinator.dispatchWarningOnce(
            context = null, dao = dao, nm = null, ruleId = "games", cycleKey = "c1",
            packageName = "com.game", minutesLeft = 5, suppressedByDnd = true, nowUtc = 25_000L, nowElapsed = 700L
        )
        assertTrue(first)
        assertFalse(duplicate)
        assertEquals("WARNING_SUPPRESSED", dao.events.last().eventType)
    }
}

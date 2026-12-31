package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch2PolicyAndReinstallTest {
    @Test
    fun childModePolicy_exemptsOmniMonitorNotificationSettings_butBlocksMainSettings() {
        assertFalse(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "OmniMonitor App notifications"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "App info OmniMonitor"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Accessibility"))
    }

    @Test
    fun reinstallGuard_factorsExtraBudgetScheduleCooldownAndPass() = runBlocking {
        val rule = LockRuleEntity(
            ruleId = "games",
            name = "Games",
            isPoolRule = true,
            dailyBudgetMs = 600_000L,
            maxSessionMs = 0L,
            cooldownMinutes = 10,
            gapForgivenessMs = 0L,
            zoneId = "UTC",
            resetHour = 4,
            rolloverEnabled = false,
            strictMode = false,
            enabled = true,
            updatedAtUtc = 1L
        )
        val dao = FakeLockDao()
        dao.upsertRule(rule)
        dao.upsertMember(LockRuleMemberEntity("games", "com.game", 0, null, "AUTO", false))
        dao.upsertPoolUsage(LockPoolUsageEntity("games", "c1", "*", -1, usedMs = 700_000L, saveGraceUsed = false, lastUpdatedUtc = 1L))

        val id = PackageIdentityKey(0, "com.game", null)
        // Extra grace (+300s -> 900s total) prevents relock when usedMs = 700s
        val withGrace = ReinstallGuard.evaluateReinstall(dao, id, nowUtcMs = 1000L, extraBudgetByRuleMs = mapOf("games" to 300_000L)) { "c1" }
        assertFalse(withGrace.shouldRelock)

        // Scheduled lock triggers relock even with grace
        val scheduled = ReinstallGuard.evaluateReinstall(dao, id, nowUtcMs = 1000L, extraBudgetByRuleMs = mapOf("games" to 300_000L), scheduledLocked = true) { "c1" }
        assertTrue(scheduled.shouldRelock)

        // Active PASS overrides relock
        dao.upsertTimer(LockTimerEntity("pass_1", "games", "*", -1, "PASS", 500L, 5000L, 500L, "test", true))
        val withPass = ReinstallGuard.evaluateReinstall(dao, id, nowUtcMs = 1000L, scheduledLocked = true) { "c1" }
        assertFalse(withPass.shouldRelock)
    }
}

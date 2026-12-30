package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CooldownAndWarningTest {
    private class FakeLockDao : LockDao {
        val timers = mutableMapOf<String, LockTimerEntity>()
        val events = mutableListOf<LockEventEntity>()
        override suspend fun upsertRule(rule: LockRuleEntity) {}
        override suspend fun getRule(ruleId: String): LockRuleEntity? = null
        override fun observeRules() = flowOf(emptyList<LockRuleEntity>())
        override suspend fun getEnabledRules() = emptyList<LockRuleEntity>()
        override suspend fun upsertMember(member: LockRuleMemberEntity) {}
        override suspend fun getMembersForRule(ruleId: String) = emptyList<LockRuleMemberEntity>()
        override suspend fun getMembersByPackage(packageName: String, userSerial: Int) = emptyList<LockRuleMemberEntity>()
        override suspend fun deleteMember(ruleId: String, packageName: String, userSerial: Int) {}
        override suspend fun upsertPoolUsage(usage: LockPoolUsageEntity) {}
        override suspend fun getPoolUsage(ruleId: String, cycleKey: String, packageName: String, userSerial: Int): LockPoolUsageEntity? = null
        override fun observeCycleUsage(cycleKey: String) = flowOf(emptyList<LockPoolUsageEntity>())
        override suspend fun getRecentPoolUsages(ruleId: String, limit: Int) = emptyList<LockPoolUsageEntity>()
        override suspend fun insertUsageJournal(entry: LockUsageJournalEntity) = 1L
        override suspend fun getUsageJournal(ruleId: String, cycleKey: String) = emptyList<LockUsageJournalEntity>()
        override suspend fun insertLockEvent(event: LockEventEntity): Long { events += event; return events.size.toLong() }
        override fun observeLockEvents(limit: Int) = flowOf(events.toList())
        override suspend fun getLockEventsBetween(startUtc: Long, endUtc: Long) = events.toList()
        override suspend fun upsertTimer(timer: LockTimerEntity) { timers[timer.timerKey] = timer }
        override suspend fun getTimer(timerKey: String) = timers[timerKey]
        override suspend fun getActiveTimers() = timers.values.filter { it.active }
        override suspend fun deactivateTimer(timerKey: String) { timers[timerKey]?.let { timers[timerKey] = it.copy(active = false) } }
        override suspend fun upsertSuspension(suspension: LockSuspensionEntity) {}
        override suspend fun getActiveSuspensions() = emptyList<LockSuspensionEntity>()
        override suspend fun markSuspensionRestored(packageName: String, userSerial: Int, restoredAtUtc: Long) {}
        override suspend fun upsertPipJournal(entry: PipAppOpJournalEntity) {}
        override suspend fun getActivePipJournals() = emptyList<PipAppOpJournalEntity>()
        override suspend fun markPipRestored(packageName: String, uid: Int, restoredAtUtc: Long) {}
        override suspend fun upsertTotpConfig(config: TotpConfigEntity) {}
        override suspend fun getTotpConfig(): TotpConfigEntity? = null
        override suspend fun insertRecoveryCodes(codes: List<TotpRecoveryCodeEntity>) {}
        override suspend fun getUnusedRecoveryCodes() = emptyList<TotpRecoveryCodeEntity>()
        override suspend fun markRecoveryCodeUsed(id: Long, usedAtUtc: Long) {}
        override suspend fun deleteRule(ruleId: String) {}
        override suspend fun deleteMembersForRule(ruleId: String) {}
        override suspend fun deleteMembersBySources(sources: List<String>) {}
        override suspend fun clearRecoveryCodes() {}
        override suspend fun pruneOldUsageJournal(cutoffUtc: Long) {}
        override suspend fun pruneOldLockEvents(cutoffUtc: Long) {}
    }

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

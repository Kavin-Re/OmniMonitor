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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReinstallGuardTest {
    private class FakeLockDao : LockDao {
        val rules = mutableMapOf<String, LockRuleEntity>()
        val members = mutableListOf<LockRuleMemberEntity>()
        val usages = mutableMapOf<String, LockPoolUsageEntity>()
        val events = mutableListOf<LockEventEntity>()

        override suspend fun upsertRule(rule: LockRuleEntity) { rules[rule.ruleId] = rule }
        override suspend fun getRule(ruleId: String) = rules[ruleId]
        override fun observeRules(): Flow<List<LockRuleEntity>> = flowOf(rules.values.toList())
        override suspend fun getEnabledRules() = rules.values.filter { it.enabled }
        override suspend fun upsertMember(member: LockRuleMemberEntity) { members += member }
        override suspend fun getMembersForRule(ruleId: String) = members.filter { it.ruleId == ruleId }
        override suspend fun getMembersByPackage(packageName: String, userSerial: Int) =
            members.filter { it.packageName == packageName && it.userSerial == userSerial }
        override suspend fun deleteMember(ruleId: String, packageName: String, userSerial: Int) {}
        override suspend fun upsertPoolUsage(usage: LockPoolUsageEntity) { usages["${usage.ruleId}:${usage.cycleKey}"] = usage }
        override suspend fun getPoolUsage(ruleId: String, cycleKey: String, packageName: String, userSerial: Int) =
            usages["$ruleId:$cycleKey"]
        override fun observeCycleUsage(cycleKey: String) = flowOf(emptyList<LockPoolUsageEntity>())
        override suspend fun getRecentPoolUsages(ruleId: String, limit: Int) = emptyList<LockPoolUsageEntity>()
        override suspend fun insertUsageJournal(entry: LockUsageJournalEntity) = 1L
        override suspend fun getUsageJournal(ruleId: String, cycleKey: String) = emptyList<LockUsageJournalEntity>()
        override suspend fun insertLockEvent(event: LockEventEntity): Long { events += event; return events.size.toLong() }
        override fun observeLockEvents(limit: Int) = flowOf(events.toList())
        override suspend fun getLockEventsBetween(startUtc: Long, endUtc: Long) = events.toList()
        override suspend fun upsertTimer(timer: LockTimerEntity) {}
        override suspend fun getTimer(timerKey: String): LockTimerEntity? = null
        override suspend fun getActiveTimers() = emptyList<LockTimerEntity>()
        override suspend fun deactivateTimer(timerKey: String) {}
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
    fun reinstallWhileLocked_preservesPoolUsageAndLogsRelockEvent() = runBlocking {
        val dao = FakeLockDao()
        dao.upsertRule(LockRuleEntity("games", "Games", true, 3_600_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L))
        dao.upsertMember(LockRuleMemberEntity("games", "com.game.locked", 0, "abc123", "CATEGORY_GAME", false))
        dao.upsertPoolUsage(LockPoolUsageEntity("games", "2026-12-24_H4_UTC", "*", -1, 3_600_000L, true, 2000L))

        val decision = ReinstallGuard.handlePackageReinstalled(
            dao = dao,
            identity = PackageIdentityKey(0, "com.game.locked", "abc123"),
            bootId = "boot-1",
            elapsedRealtimeProvider = { 5000L },
            cycleKeyProvider = { "2026-12-24_H4_UTC" }
        )
        assertTrue(decision.shouldRelock)
        assertFalse(decision.signerChanged)
        assertEquals(1, dao.events.size)
        assertEquals("REINSTALLED_WHILE_LOCKED", dao.events[0].eventType)
    }
}

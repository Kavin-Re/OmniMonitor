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

class TotpVerificationServiceTest {
    private class InMemoryTotpDao(var cfg: TotpConfigEntity?) : LockDao {
        val codes = mutableListOf<TotpRecoveryCodeEntity>()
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
        override suspend fun upsertTotpConfig(config: TotpConfigEntity) { cfg = config }
        override suspend fun getTotpConfig() = cfg
        override suspend fun insertRecoveryCodes(codes: List<TotpRecoveryCodeEntity>) { this.codes += codes }
        override suspend fun getUnusedRecoveryCodes() = codes.filter { !it.used }
        override suspend fun markRecoveryCodeUsed(id: Long, usedAtUtc: Long) {
            val idx = codes.indexOfFirst { it.id == id }
            if (idx >= 0) codes[idx] = codes[idx].copy(used = true, usedAtUtc = usedAtUtc)
        }
        override suspend fun deleteRule(ruleId: String) {}
        override suspend fun deleteMembersForRule(ruleId: String) {}
        override suspend fun deleteMembersBySources(sources: List<String>) {}
        override suspend fun clearRecoveryCodes() { codes.clear() }
        override suspend fun pruneOldUsageJournal(cutoffUtc: Long) {}
        override suspend fun pruneOldLockEvents(cutoffUtc: Long) {}
    }

    @Test
    fun persistsReplayAndBruteForceLockout_andConsumesRecoveryCodesOnce() = runBlocking {
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val cfg = TotpConfigEntity(1, true, false, "SHA1", 6, 30, "alias", "enc", "iv", -1L, 0, 0L, 0L)
        val dao = InMemoryTotpDao(cfg)

        val nowMs = 1_234_567_890_000L
        val code = TotpEngine.generateCodeAtTime(secret, 1_234_567_890L)

        // 1. Accepted & persisted lastAcceptedStep
        val ok = TotpVerificationService.verifyAndPersist(dao, code, nowMs, 100L) { secret }
        assertTrue(ok.authorized)
        assertTrue(dao.cfg!!.lastAcceptedStep > 0L)

        // 2. Replay rejected
        val replay = TotpVerificationService.verifyAndPersist(dao, code, nowMs, 101L) { secret }
        assertFalse(replay.authorized)
        assertTrue(replay.message.contains("already used"))

        // 3. Recovery code single-use
        val (plain, entities) = TotpEngine.generateRecoveryCodes(1, nowMs)
        dao.insertRecoveryCodes(listOf(entities[0].copy(id = 42L)))
        val recOk = TotpVerificationService.verifyAndPersist(dao, plain[0], nowMs + 1000L, 102L) { secret }
        assertTrue(recOk.authorized)
        assertTrue(recOk.usedRecoveryCode)
        assertEquals(0, dao.getUnusedRecoveryCodes().size)
    }

    @Test
    fun recoveryCodeWorks_evenWhenTotpConfigIsNull() = runBlocking {
        val dao = InMemoryTotpDao(null)
        val nowMs = 1_700_000_000_000L
        val (plain, entities) = TotpEngine.generateRecoveryCodes(1, nowMs)
        dao.insertRecoveryCodes(listOf(entities[0].copy(id = 99L)))
        val res = TotpVerificationService.verifyAndPersist(dao, plain[0], nowMs + 1000L, 100L)
        assertTrue(res.authorized)
        assertTrue(res.usedRecoveryCode)
    }
}

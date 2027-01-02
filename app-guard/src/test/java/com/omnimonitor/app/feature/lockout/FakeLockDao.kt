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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** Keeps every row in memory and answers like the real queries. FakeLockDaoContractTest compares it with Room. */
class FakeLockDao(private var totpConfig: TotpConfigEntity? = null) : LockDao {
    private val rules = linkedMapOf<String, LockRuleEntity>()
    private val members = linkedMapOf<Triple<String, String, Int>, LockRuleMemberEntity>()
    private val usages = linkedMapOf<List<Any>, LockPoolUsageEntity>()
    private val journal = mutableListOf<LockUsageJournalEntity>()
    private val timers = linkedMapOf<String, LockTimerEntity>()
    private val suspensions = linkedMapOf<Pair<String, Int>, LockSuspensionEntity>()
    private val pip = linkedMapOf<Pair<String, Int>, PipAppOpJournalEntity>()
    private val codes = linkedMapOf<Long, TotpRecoveryCodeEntity>()
    private val changes = MutableStateFlow(0)
    private var lastId = 0L

    /** In the order they were written. */
    val events = mutableListOf<LockEventEntity>()

    private fun changed() { changes.value++ }
    private fun <T> observe(query: () -> T): Flow<T> = changes.map { query() }

    override suspend fun upsertRule(rule: LockRuleEntity) { rules[rule.ruleId] = rule; changed() }
    override suspend fun getRule(ruleId: String) = rules[ruleId]
    override fun observeRules() = observe { rules.values.sortedBy { it.name } }
    override suspend fun getAllRules() = rules.values.toList()
    override suspend fun getEnabledRules() = rules.values.filter { it.enabled }
    override suspend fun deleteRule(ruleId: String) { rules -= ruleId; changed() }

    override suspend fun upsertMember(member: LockRuleMemberEntity) {
        members[Triple(member.ruleId, member.packageName, member.userSerial)] = member
    }
    override suspend fun getMembersForRule(ruleId: String) = members.values.filter { it.ruleId == ruleId }
    override suspend fun getMembersByPackage(packageName: String, userSerial: Int) =
        members.values.filter { it.packageName == packageName && it.userSerial == userSerial }
    override suspend fun deleteMember(ruleId: String, packageName: String, userSerial: Int) {
        members -= Triple(ruleId, packageName, userSerial)
    }
    override suspend fun deleteMembersForRule(ruleId: String) { members.values.removeAll { it.ruleId == ruleId } }
    override suspend fun deleteMembersBySources(sources: List<String>) { members.values.removeAll { it.source in sources } }

    override suspend fun upsertPoolUsage(usage: LockPoolUsageEntity) {
        usages[listOf(usage.ruleId, usage.cycleKey, usage.packageName, usage.userSerial)] = usage
        changed()
    }
    override suspend fun getPoolUsage(ruleId: String, cycleKey: String, packageName: String, userSerial: Int) =
        usages[listOf(ruleId, cycleKey, packageName, userSerial)]
    override fun observeCycleUsage(cycleKey: String) = observe { usages.values.filter { it.cycleKey == cycleKey } }
    override suspend fun getRecentPoolUsages(ruleId: String, limit: Int) =
        usages.values.filter { it.ruleId == ruleId && it.packageName == "*" }.sortedByDescending { it.cycleKey }.take(limit)

    override suspend fun insertUsageJournal(entry: LockUsageJournalEntity): Long {
        journal += entry.copy(id = ++lastId)
        return lastId
    }
    override suspend fun getUsageJournal(ruleId: String, cycleKey: String) =
        journal.filter { it.ruleId == ruleId && it.cycleKey == cycleKey }.sortedByDescending { it.recordedAtUtc }.take(5000)
    override suspend fun getUsageByMinute(ruleId: String, day: String) =
        journal.filter { it.ruleId == ruleId && it.cycleKey.startsWith(day) }
            .groupBy { listOf(it.packageName, it.userSerial, it.source, it.recordedAtUtc / 60_000L) }.values
            .map { rows ->
                rows.minBy { it.id }.copy(
                    cycleKey = rows.minOf { it.cycleKey }, bootId = rows.minOf { it.bootId },
                    startElapsedMs = rows.minOf { it.startElapsedMs }, endElapsedMs = rows.maxOf { it.endElapsedMs },
                    deltaMs = rows.sumOf { it.deltaMs }, recordedAtUtc = rows.maxOf { it.recordedAtUtc }
                )
            }.sortedBy { it.recordedAtUtc }
    override suspend fun pruneOldUsageJournal(cutoffUtc: Long) { journal.removeAll { it.recordedAtUtc < cutoffUtc } }

    override suspend fun insertLockEvent(event: LockEventEntity): Long {
        events += event.copy(id = ++lastId)
        changed()
        return lastId
    }
    override fun observeLockEventsOfTypes(types: List<String>, limit: Int): Flow<List<LockEventEntity>> =
        observe { events.filter { it.eventType in types }.sortedByDescending { it.timestampUtc }.take(limit) }
    override suspend fun updateLockEventDetail(id: Long, detail: String) {
        events.replaceAll { if (it.id == id) it.copy(detail = detail) else it }
        changed()
    }
    override fun observeLockEvents(limit: Int) = observe { events.sortedByDescending { it.timestampUtc }.take(limit) }
    override suspend fun getLockEventsBetween(startUtc: Long, endUtc: Long) =
        events.filter { it.timestampUtc in startUtc..endUtc }.sortedByDescending { it.timestampUtc }
    override suspend fun pruneOldLockEvents(cutoffUtc: Long) { events.removeAll { it.timestampUtc < cutoffUtc }; changed() }

    override suspend fun upsertTimer(timer: LockTimerEntity) { timers[timer.timerKey] = timer }
    override suspend fun getTimer(timerKey: String) = timers[timerKey]
    override suspend fun getActiveTimers() = timers.values.filter { it.active }
    override suspend fun deleteTimer(timerKey: String) {
        timers.remove(timerKey)
    }

    override suspend fun deactivateTimer(timerKey: String) {
        timers.computeIfPresent(timerKey) { _, row -> row.copy(active = false) }
    }

    override suspend fun upsertSuspension(suspension: LockSuspensionEntity) {
        suspensions[suspension.packageName to suspension.userSerial] = suspension
    }
    override suspend fun getActiveSuspensions() = suspensions.values.filter { it.status == "SUSPENDED" }
    override suspend fun markSuspensionRestored(packageName: String, userSerial: Int, restoredAtUtc: Long) {
        suspensions.computeIfPresent(packageName to userSerial) { _, row -> row.copy(status = "RESTORED", restoredAtUtc = restoredAtUtc) }
    }

    override suspend fun upsertPipJournal(entry: PipAppOpJournalEntity) { pip[entry.packageName to entry.uid] = entry }
    override suspend fun getActivePipJournals() = pip.values.filter { it.active }
    override suspend fun markPipRestored(packageName: String, uid: Int, restoredAtUtc: Long) {
        pip.computeIfPresent(packageName to uid) { _, row -> row.copy(active = false, restoredAtUtc = restoredAtUtc) }
    }

    override suspend fun upsertTotpConfig(config: TotpConfigEntity) { totpConfig = config }
    override suspend fun getTotpConfig() = totpConfig
    override suspend fun insertRecoveryCodes(codes: List<TotpRecoveryCodeEntity>) {
        for (code in codes) {
            val id = if (code.id == 0L) ++lastId else code.id
            this.codes[id] = code.copy(id = id)
        }
    }
    override suspend fun getUnusedRecoveryCodes() = codes.values.filter { !it.used }
    override suspend fun getAllRecoveryCodes() = codes.values.toList()
    override suspend fun markRecoveryCodeUsed(id: Long, usedAtUtc: Long) {
        codes.computeIfPresent(id) { _, row -> row.copy(used = true, usedAtUtc = usedAtUtc) }
    }
    override suspend fun clearRecoveryCodes() { codes.clear() }
}

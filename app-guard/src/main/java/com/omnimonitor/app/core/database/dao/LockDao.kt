package com.omnimonitor.app.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.feature.lockout.UsageDelta
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LockDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRule(rule: LockRuleEntity)

    @Query("SELECT * FROM lock_rules WHERE ruleId = :ruleId")
    suspend fun getRule(ruleId: String): LockRuleEntity?

    @Query("SELECT * FROM lock_rules ORDER BY name ASC")
    fun observeRules(): Flow<List<LockRuleEntity>>

    @Query("SELECT * FROM lock_rules")
    suspend fun getAllRules(): List<LockRuleEntity>

    @Query("SELECT * FROM lock_rules WHERE enabled = 1")
    suspend fun getEnabledRules(): List<LockRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMember(member: LockRuleMemberEntity)

    @Query("SELECT * FROM lock_rule_members WHERE ruleId = :ruleId")
    suspend fun getMembersForRule(ruleId: String): List<LockRuleMemberEntity>

    @Query("SELECT * FROM lock_rule_members WHERE packageName = :packageName AND userSerial = :userSerial")
    suspend fun getMembersByPackage(packageName: String, userSerial: Int): List<LockRuleMemberEntity>

    @Query("DELETE FROM lock_rule_members WHERE ruleId = :ruleId AND packageName = :packageName AND userSerial = :userSerial")
    suspend fun deleteMember(ruleId: String, packageName: String, userSerial: Int)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPoolUsage(usage: LockPoolUsageEntity)

    @Query("SELECT * FROM lock_pool_usage WHERE ruleId = :ruleId AND cycleKey = :cycleKey AND packageName = :packageName AND userSerial = :userSerial")
    suspend fun getPoolUsage(ruleId: String, cycleKey: String, packageName: String = "*", userSerial: Int = -1): LockPoolUsageEntity?

    @Query("SELECT * FROM lock_pool_usage WHERE cycleKey = :cycleKey")
    fun observeCycleUsage(cycleKey: String): Flow<List<LockPoolUsageEntity>>

    @Query("SELECT * FROM lock_pool_usage WHERE ruleId = :ruleId AND packageName = '*' ORDER BY cycleKey DESC LIMIT :limit")
    suspend fun getRecentPoolUsages(ruleId: String, limit: Int = 7): List<LockPoolUsageEntity>

    @Insert
    suspend fun insertUsageJournal(entry: LockUsageJournalEntity): Long

    @androidx.room.Transaction
    suspend fun addUsage(deltas: List<UsageDelta>, countedUntil: LockTimerEntity? = null) {
        for (delta in deltas) {
            upsertPoolUsage(delta.addTo(getPoolUsage(delta.ruleId, delta.cycleKey)))
            delta.journal.forEach { insertUsageJournal(it) }
        }
        if (countedUntil != null) upsertTimer(countedUntil)
    }

    @Query("SELECT * FROM lock_usage_journal WHERE ruleId = :ruleId AND cycleKey = :cycleKey ORDER BY recordedAtUtc DESC LIMIT 5000")
    suspend fun getUsageJournal(ruleId: String, cycleKey: String): List<LockUsageJournalEntity>

    /**
     * One day of usage, with the ticks of each minute added up: a tick every 1.5 seconds is too much to load for hours of
     * play. [day] is the date a cycle key starts with, so a changed reset hour or time zone does not hide older days.
     */
    @Query(
        "SELECT MIN(id) AS id, ruleId, MIN(cycleKey) AS cycleKey, packageName, userSerial, MIN(bootId) AS bootId, " +
            "MIN(startElapsedMs) AS startElapsedMs, MAX(endElapsedMs) AS endElapsedMs, SUM(deltaMs) AS deltaMs, " +
            "source, MAX(recordedAtUtc) AS recordedAtUtc FROM lock_usage_journal " +
            "WHERE ruleId = :ruleId AND cycleKey >= :day AND cycleKey < :day || '~' " +
            "GROUP BY ruleId, packageName, userSerial, source, recordedAtUtc / 60000 ORDER BY recordedAtUtc ASC"
    )
    suspend fun getUsageByMinute(ruleId: String, day: String): List<LockUsageJournalEntity>

    @Insert
    suspend fun insertLockEvent(event: LockEventEntity): Long

    @Query("SELECT * FROM lock_events ORDER BY timestampUtc DESC LIMIT :limit")
    fun observeLockEvents(limit: Int = 100): Flow<List<LockEventEntity>>

    @Query("SELECT * FROM lock_events WHERE eventType IN (:types) ORDER BY timestampUtc DESC, id DESC LIMIT :limit")
    fun observeLockEventsOfTypes(types: List<String>, limit: Int): Flow<List<LockEventEntity>>

    @Query("UPDATE lock_events SET detail = :detail WHERE id = :id")
    suspend fun updateLockEventDetail(id: Long, detail: String)

    @Query("SELECT * FROM lock_events WHERE timestampUtc BETWEEN :startUtc AND :endUtc ORDER BY timestampUtc DESC")
    suspend fun getLockEventsBetween(startUtc: Long, endUtc: Long): List<LockEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTimer(timer: LockTimerEntity)

    @Query("SELECT * FROM lock_timers WHERE timerKey = :timerKey")
    suspend fun getTimer(timerKey: String): LockTimerEntity?

    @Query("SELECT * FROM lock_timers WHERE active = 1")
    suspend fun getActiveTimers(): List<LockTimerEntity>

    @Query("DELETE FROM lock_timers WHERE timerKey = :timerKey")
    suspend fun deleteTimer(timerKey: String)

    @Query("UPDATE lock_timers SET active = 0 WHERE timerKey = :timerKey")
    suspend fun deactivateTimer(timerKey: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSuspension(suspension: LockSuspensionEntity)

    @Query("SELECT * FROM lock_suspensions WHERE status = 'SUSPENDED'")
    suspend fun getActiveSuspensions(): List<LockSuspensionEntity>

    @Query("UPDATE lock_suspensions SET status = 'RESTORED', restoredAtUtc = :restoredAtUtc WHERE packageName = :packageName AND userSerial = :userSerial")
    suspend fun markSuspensionRestored(packageName: String, userSerial: Int, restoredAtUtc: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPipJournal(entry: PipAppOpJournalEntity)

    @Query("SELECT * FROM pip_appop_journal WHERE active = 1")
    suspend fun getActivePipJournals(): List<PipAppOpJournalEntity>

    @Query("UPDATE pip_appop_journal SET active = 0, restoredAtUtc = :restoredAtUtc WHERE packageName = :packageName AND uid = :uid")
    suspend fun markPipRestored(packageName: String, uid: Int, restoredAtUtc: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTotpConfig(config: TotpConfigEntity)

    @Query("SELECT * FROM totp_config WHERE id = 1")
    suspend fun getTotpConfig(): TotpConfigEntity?

    @Insert
    suspend fun insertRecoveryCodes(codes: List<TotpRecoveryCodeEntity>)

    @Query("SELECT * FROM totp_recovery_codes WHERE used = 0")
    suspend fun getUnusedRecoveryCodes(): List<TotpRecoveryCodeEntity>

    @Query("SELECT * FROM totp_recovery_codes")
    suspend fun getAllRecoveryCodes(): List<TotpRecoveryCodeEntity>

    @Query("UPDATE totp_recovery_codes SET used = 1, usedAtUtc = :usedAtUtc WHERE id = :id")
    suspend fun markRecoveryCodeUsed(id: Long, usedAtUtc: Long)

    @Query("DELETE FROM totp_recovery_codes")
    suspend fun clearRecoveryCodes()

    @Query("DELETE FROM lock_rules WHERE ruleId = :ruleId")
    suspend fun deleteRule(ruleId: String)

    @Query("DELETE FROM lock_rule_members WHERE ruleId = :ruleId")
    suspend fun deleteMembersForRule(ruleId: String)

    @Query("DELETE FROM lock_rule_members WHERE source IN (:sources)")
    suspend fun deleteMembersBySources(sources: List<String>)

    @Transaction
    suspend fun deleteCustomRuleWithMembers(ruleId: String) {
        deleteMembersForRule(ruleId)
        deleteRule(ruleId)
    }

    @Transaction
    suspend fun replaceRecoveryCodes(codes: List<TotpRecoveryCodeEntity>) {
        clearRecoveryCodes()
        if (codes.isNotEmpty()) insertRecoveryCodes(codes)
    }

    @Query("DELETE FROM lock_usage_journal WHERE recordedAtUtc < :cutoffUtc")
    suspend fun pruneOldUsageJournal(cutoffUtc: Long)

    @Query("DELETE FROM lock_events WHERE timestampUtc < :cutoffUtc")
    suspend fun pruneOldLockEvents(cutoffUtc: Long)
}

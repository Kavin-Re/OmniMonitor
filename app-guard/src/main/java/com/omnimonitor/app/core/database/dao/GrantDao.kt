package com.omnimonitor.app.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.omnimonitor.app.core.database.entity.LockGrantEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity

@Dao
interface GrantDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(grant: LockGrantEntity)

    /** Returns -1 when the grant already exists, which is how once-per-day grants stay once per day. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOnce(grant: LockGrantEntity): Long

    @Query("SELECT * FROM lock_grants WHERE ruleId = :ruleId AND active = 1 AND expiresAtUtc > :nowUtc")
    suspend fun getLive(ruleId: String, nowUtc: Long): List<LockGrantEntity>

    @Query("SELECT * FROM lock_grants WHERE ruleId = :ruleId AND type = :type AND active = 1 AND expiresAtUtc > :sinceUtc")
    suspend fun getSince(ruleId: String, type: String, sinceUtc: Long): List<LockGrantEntity>

    @Query("SELECT * FROM lock_grants WHERE grantId = :grantId")
    suspend fun get(grantId: String): LockGrantEntity?

    @Query("UPDATE lock_grants SET active = 0 WHERE ruleId = :ruleId AND type = :type AND active = 1")
    suspend fun endType(ruleId: String, type: String)

    /** Extra time and borrowed minutes belong to a day, so they follow it into another time zone. */
    @Query(
        "UPDATE lock_grants SET cycleKey = REPLACE(cycleKey, :oldZone, :newZone), expiresAtUtc = expiresAtUtc + :shiftMs " +
            "WHERE ruleId = :ruleId AND active = 1 AND cycleKey LIKE '%' || :oldZone"
    )
    suspend fun moveDays(ruleId: String, oldZone: String, newZone: String, shiftMs: Long)

    @Query("DELETE FROM lock_grants WHERE expiresAtUtc < :beforeUtc")
    suspend fun deleteExpiredBefore(beforeUtc: Long)

    @Query("UPDATE lock_timers SET active = 0 WHERE ruleId = :ruleId AND timerType IN ('PASS', 'BREAK_GLASS', 'APP_PASS') AND active = 1")
    suspend fun endPasses(ruleId: String)

    @Query("UPDATE lock_timers SET active = 0 WHERE ruleId = :ruleId AND timerType = 'STUDY_SPRINT' AND active = 1")
    suspend fun endStudySprint(ruleId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTimer(timer: LockTimerEntity)

    @Transaction
    suspend fun startLockNow(grant: LockGrantEntity) {
        endPasses(grant.ruleId)
        upsert(grant)
    }

    /** A lock-now and a study sprint outrank a pass, so without ending them the pass would open nothing. */
    @Transaction
    suspend fun startPass(timer: LockTimerEntity, lockNowType: String) {
        endStudySprint(timer.ruleId)
        endType(timer.ruleId, lockNowType)
        upsertTimer(timer)
    }

    @Transaction
    suspend fun insertPairOnce(first: LockGrantEntity, second: LockGrantEntity): Boolean {
        if (insertOnce(first) == -1L) return false
        upsert(second)
        return true
    }
}

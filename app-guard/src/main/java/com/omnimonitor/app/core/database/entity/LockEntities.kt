package com.omnimonitor.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "lock_rules",
    indices = [Index(value = ["enabled"])]
)
data class LockRuleEntity(
    @PrimaryKey val ruleId: String,
    val name: String,
    val isPoolRule: Boolean,
    val dailyBudgetMs: Long,
    val maxSessionMs: Long,
    val cooldownMinutes: Int,
    val gapForgivenessMs: Long,
    val zoneId: String,
    val resetHour: Int,
    val rolloverEnabled: Boolean,
    val enabled: Boolean,
    val strictMode: Boolean,
    val updatedAtUtc: Long,
    /** The days follow [com.omnimonitor.app.feature.lockout.WeekendPool], and [dailyBudgetMs] waits until it is off. */
    val weekendOnly: Boolean = false
)

@Entity(
    tableName = "lock_rule_members",
    primaryKeys = ["ruleId", "packageName", "userSerial"],
    indices = [Index(value = ["packageName", "userSerial"])]
)
data class LockRuleMemberEntity(
    val ruleId: String,
    val packageName: String,
    val userSerial: Int,
    val signerSha256: String?,
    val source: String,
    val excluded: Boolean
)

@Entity(
    tableName = "lock_pool_usage",
    primaryKeys = ["ruleId", "cycleKey", "packageName", "userSerial"],
    indices = [Index(value = ["cycleKey"])]
)
data class LockPoolUsageEntity(
    val ruleId: String,
    val cycleKey: String,
    val packageName: String,
    val userSerial: Int,
    val usedMs: Long,
    val saveGraceUsed: Boolean,
    val lastUpdatedUtc: Long,
    val saveGraceBudgetMs: Long = 0L
)

@Entity(
    tableName = "lock_usage_journal",
    indices = [
        Index(value = ["ruleId", "cycleKey"]),
        Index(value = ["packageName", "userSerial"])
    ]
)
data class LockUsageJournalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ruleId: String,
    val cycleKey: String,
    val packageName: String,
    val userSerial: Int,
    val bootId: String,
    val startElapsedMs: Long,
    val endElapsedMs: Long,
    val deltaMs: Long,
    val source: String,
    val recordedAtUtc: Long
)

@Entity(
    tableName = "lock_events",
    indices = [
        Index(value = ["timestampUtc"]),
        Index(value = ["ruleId", "timestampUtc"]),
        Index(value = ["eventType"])
    ]
)
data class LockEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampUtc: Long,
    val elapsedRealtimeMs: Long,
    val bootId: String,
    val ruleId: String?,
    val packageName: String?,
    val userSerial: Int?,
    val eventType: String,
    val detail: String,
    val metadataJson: String?
)

@Entity(
    tableName = "lock_timers",
    indices = [
        Index(value = ["ruleId", "active"]),
        Index(value = ["active"])
    ]
)
data class LockTimerEntity(
    @PrimaryKey val timerKey: String,
    val ruleId: String,
    val packageName: String,
    val userSerial: Int,
    val timerType: String,
    val startedAtUtc: Long,
    val expiresAtUtc: Long,
    val lastActiveElapsedMs: Long,
    val bootId: String,
    val active: Boolean
)

@Entity(
    tableName = "lock_suspensions",
    primaryKeys = ["packageName", "userSerial"],
    indices = [Index(value = ["status"])]
)
data class LockSuspensionEntity(
    val packageName: String,
    val userSerial: Int,
    val ruleId: String,
    val suspendedAtUtc: Long,
    val priorFlagSuspended: Boolean,
    val restoredAtUtc: Long?,
    val status: String
)

@Entity(
    tableName = "pip_appop_journal",
    primaryKeys = ["packageName", "uid"],
    indices = [Index(value = ["active"])]
)
data class PipAppOpJournalEntity(
    val packageName: String,
    val uid: Int,
    val priorMode: Int,
    val changedAtUtc: Long,
    val restoredAtUtc: Long?,
    val active: Boolean
)

@Entity(tableName = "totp_config")
data class TotpConfigEntity(
    @PrimaryKey val id: Int = 1,
    val enabled: Boolean,
    val partnerMode: Boolean,
    val algorithm: String,
    val digits: Int,
    val periodSeconds: Int,
    val keystoreAlias: String,
    val encryptedSecretBase64: String,
    val ivBase64: String,
    val lastAcceptedStep: Long,
    val failedAttempts: Int,
    val lockoutUntilUtc: Long,
    val updatedAtUtc: Long
)

@Entity(
    tableName = "totp_recovery_codes",
    indices = [Index(value = ["used"])]
)
data class TotpRecoveryCodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val codeHashHex: String,
    val saltHex: String,
    val used: Boolean,
    val usedAtUtc: Long?,
    val createdAtUtc: Long
)

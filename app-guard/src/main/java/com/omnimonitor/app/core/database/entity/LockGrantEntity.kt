package com.omnimonitor.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One change to what a rule allows, with the time it stops applying.
 * [cycleKey] is set for grants that belong to a single day; the others end at [expiresAtUtc].
 */
@Entity(tableName = "lock_grants", indices = [Index(value = ["ruleId", "active"])])
data class LockGrantEntity(
    @PrimaryKey val grantId: String,
    val ruleId: String,
    val type: String,
    val minutes: Int,
    val cycleKey: String?,
    val startsAtUtc: Long,
    val expiresAtUtc: Long,
    val source: String,
    val active: Boolean = true
)

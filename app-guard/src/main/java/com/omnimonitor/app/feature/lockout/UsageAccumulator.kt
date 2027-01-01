package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Time of one rule and cycle that still has to be added to the saved row. */
data class UsageDelta(
    val ruleId: String,
    val cycleKey: String,
    val deltaMs: Long,
    val nowUtcMs: Long,
    /** The daily limit for which the two minutes to save were used, or null when they were not. */
    val graceBudgetMs: Long? = null,
    val journal: List<LockUsageJournalEntity> = emptyList()
) {
    fun addTo(row: LockPoolUsageEntity?): LockPoolUsageEntity {
        val added = LockPolicyEngine.addUnionPoolDelta(row, ruleId, cycleKey, deltaMs, nowUtcMs)
        return if (graceBudgetMs == null) added else SaveGrace.markUsed(added, graceBudgetMs)
    }

    operator fun plus(next: UsageDelta) = next.copy(
        deltaMs = deltaMs + next.deltaMs,
        graceBudgetMs = listOfNotNull(graceBudgetMs, next.graceBudgetMs).maxOrNull(),
        journal = (journal + next.journal).groupBy { it.packageName to it.source }.values.map { parts ->
            parts.last().copy(
                startElapsedMs = parts.minOf { it.startElapsedMs },
                deltaMs = parts.sumOf { it.deltaMs }
            )
        }
    )
}

/**
 * Collects the time counted by each tick and saves it every [flushAfterMs], so that an hour of play is a few hundred
 * writes and not several thousand. Everything that reads usage calls [flush] first. When Android ends the process, at
 * most this much time is lost.
 */
object UsageAccumulator {
    const val FLUSH_AFTER_MS = 15_000L

    @Volatile
    internal var flushAfterMs = FLUSH_AFTER_MS

    private val mutex = Mutex()
    private val pending = LinkedHashMap<Pair<String, String>, UsageDelta>()
    private var pendingSinceElapsedMs = 0L

    /** The saved row plus what is not saved yet. */
    suspend fun current(dao: LockDao, ruleId: String, cycleKey: String): LockPoolUsageEntity? = mutex.withLock {
        val row = dao.getPoolUsage(ruleId, cycleKey)
        pending[ruleId to cycleKey]?.addTo(row) ?: row
    }

    suspend fun add(delta: UsageDelta, nowElapsedMs: Long) = mutex.withLock {
        if (pending.isEmpty()) pendingSinceElapsedMs = nowElapsedMs
        val key = delta.ruleId to delta.cycleKey
        pending[key] = pending[key]?.plus(delta) ?: delta
    }

    /** True when something was saved. What could not be saved stays for the next try. */
    suspend fun flushIfDue(dao: LockDao, nowElapsedMs: Long): Boolean =
        mutex.withLock { nowElapsedMs - pendingSinceElapsedMs !in 0 until flushAfterMs && save(dao) }

    suspend fun flush(dao: LockDao): Boolean = mutex.withLock { save(dao) }

    private suspend fun save(dao: LockDao): Boolean {
        if (pending.isEmpty()) return false
        dao.addUsage(pending.values.toList())
        pending.clear()
        return true
    }

    /** After a restore: this time belongs to the database that was replaced. */
    internal suspend fun clear() = mutex.withLock { pending.clear() }
}

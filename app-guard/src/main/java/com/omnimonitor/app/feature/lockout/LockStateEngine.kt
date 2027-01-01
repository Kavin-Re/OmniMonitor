package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor

/** What one enabled rule says right now, without looking at which app is on screen. */
data class RuleLockInput(
    val ruleId: String,
    val members: Set<String>,
    /** Members the rule must not lock now: count-only apps, and shared apps that go through the chooser. */
    val exemptMembers: Set<String> = emptySet(),
    val usedMs: Long,
    val effectiveBudgetMs: Long,
    val saveGraceUsed: Boolean,
    val hasActivePass: Boolean,
    val studySprintActive: Boolean,
    val cooldownActive: Boolean,
    val scheduledLock: Boolean,
    /** A parent asked for a lock now. It wins over a pass, the schedule and any budget left. */
    val lockNow: Boolean = false,
    val saveGraceBudgetMs: Long = 0L
)

/** The set of packages that should be locked, each with the rule that locks it. */
data class DesiredLockState(val ruleByPackage: Map<String, String> = emptyMap()) {
    val packages: Set<String> get() = ruleByPackage.keys
}

/** Decides lock state from policy only, so it is the same on the launcher as inside the locked app. */
object LockStateEngine {
    fun isRuleLocked(input: RuleLockInput): Boolean {
        if (input.lockNow) return true
        if (input.hasActivePass && !input.studySprintActive) return false
        if (input.studySprintActive || input.scheduledLock || input.cooldownActive) return true
        if (input.usedMs < input.effectiveBudgetMs) return false
        // Same save grace check as SessionEnforcementEngine.evaluateTick.
        val usageStub = com.omnimonitor.app.core.database.entity.LockPoolUsageEntity(
            ruleId = input.ruleId,
            cycleKey = "",
            packageName = "*",
            userSerial = -1,
            usedMs = input.usedMs,
            saveGraceUsed = input.saveGraceUsed,
            lastUpdatedUtc = 0L,
            saveGraceBudgetMs = input.saveGraceBudgetMs
        )
        val graceLeft = SaveGrace.isLeft(usageStub, input.effectiveBudgetMs) &&
            input.usedMs < input.effectiveBudgetMs + SessionEnforcementEngine.SAVE_GRACE_MS
        return !graceLeft
    }

    /**
     * [rulesLockedThisTick] adds rules that became locked during the tick, such as a session limit just reached.
     * [enforcedThisTick] maps each package the tick acted on to its rule. Those stay in the set even when exempt,
     * so the reconciler never undoes a lock in the same tick that applied it.
     */
    fun computeDesired(
        inputs: List<RuleLockInput>,
        rulesLockedThisTick: Set<String> = emptySet(),
        enforcedThisTick: Map<String, String> = emptyMap()
    ): DesiredLockState {
        val out = linkedMapOf<String, String>()
        for (input in inputs) {
            if (!isRuleLocked(input) && input.ruleId !in rulesLockedThisTick) continue
            for (pkg in input.members - input.exemptMembers) out.putIfAbsent(pkg, input.ruleId)
        }
        enforcedThisTick.forEach { (pkg, ruleId) -> out.putIfAbsent(pkg, ruleId) }
        return DesiredLockState(out)
    }
}

/** Undoes suspensions through whatever privilege this phone has at the moment. */
interface SuspensionReleaser {
    fun isAvailable(): Boolean

    /** Returns true only when the package manager accepted the unsuspend. */
    suspend fun unsuspend(packageName: String, userSerial: Int): Boolean
}

/**
 * Compares the suspension journal with the desired lock state and releases whatever should no longer be locked.
 * A journal row is closed only after the release succeeded, so nothing is forgotten while Shizuku or root is away.
 */
class SuspensionReconciler(
    private val releaser: SuspensionReleaser,
    private val isInstalled: (String) -> Boolean = { true }
) {
    private data class Retry(val failures: Int, val notBeforeElapsedMs: Long)

    // releaseAllLocks can run beside a tick.
    private val retries = java.util.concurrent.ConcurrentHashMap<String, Retry>()

    suspend fun reconcile(
        dao: LockDao,
        desiredLocked: Set<String>,
        nowUtc: Long,
        nowElapsedMs: Long,
        ignoreBackoff: Boolean = false
    ): Set<String> {
        val stale = dao.getActiveSuspensions().filter { it.packageName !in desiredLocked }
        if (stale.isEmpty()) return emptySet()
        val released = linkedSetOf<String>()
        val available = releaser.isAvailable()
        for (row in stale) {
            val key = "${row.userSerial}:${row.packageName}"
            if (!isInstalled(row.packageName)) {
                // Uninstalling clears the suspension, so there is nothing left to undo.
                dao.markSuspensionRestored(row.packageName, row.userSerial, nowUtc)
                retries.remove(key)
                continue
            }
            if (!available) continue
            val done = attempt(key, nowElapsedMs, ignoreBackoff) {
                releaser.unsuspend(row.packageName, row.userSerial)
            }
            if (done) {
                dao.markSuspensionRestored(row.packageName, row.userSerial, nowUtc)
                released += row.packageName
            }
        }
        return released
    }

    /** Restores picture-in-picture for apps that are no longer locked. Returns how many were restored. */
    suspend fun restorePip(
        dao: LockDao,
        desiredLocked: Set<String>,
        executor: ShellCommandExecutor,
        executorAvailable: () -> Boolean,
        nowElapsedMs: Long,
        ignoreBackoff: Boolean = false
    ): Int {
        val stale = dao.getActivePipJournals().map { it.packageName }.distinct().filter { it !in desiredLocked }
        if (stale.isEmpty() || !executorAvailable()) return 0
        return stale.count { pkg ->
            attempt("pip:$pkg", nowElapsedMs, ignoreBackoff) {
                LockoutEnforcer.restorePipJournals(dao, executor) { it == pkg } > 0
            }
        }
    }

    /** Runs [action] unless an earlier failure is still backing off. Each failure doubles the wait. */
    private suspend fun attempt(
        key: String,
        nowElapsedMs: Long,
        ignoreBackoff: Boolean,
        action: suspend () -> Boolean
    ): Boolean {
        val retry = retries[key]
        if (!ignoreBackoff && retry != null && nowElapsedMs < retry.notBeforeElapsedMs) return false
        if (action()) {
            retries.remove(key)
            return true
        }
        val failures = (retry?.failures ?: 0) + 1
        val delayMs = (BASE_RETRY_MS shl (failures - 1).coerceAtMost(6)).coerceAtMost(MAX_RETRY_MS)
        retries[key] = Retry(failures, nowElapsedMs + delayMs)
        return false
    }

    companion object {
        const val BASE_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 5 * 60_000L
    }
}

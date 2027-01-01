package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import java.time.Instant
import java.time.ZoneId

sealed interface PolicyMutationResult {
    data class Allowed(val rule: LockRuleEntity, val isTightening: Boolean) : PolicyMutationResult
    data class Denied(val code: String, val reasons: List<String>) : PolicyMutationResult
}

object LockPolicyEngine {
    const val UNION_PACKAGE = "*"
    const val UNION_USER_SERIAL = -1

    /**
     * Computes a DST-safe cycle key using pinned (zoneId, resetHour).
     * Spring-forward (23h) and fall-back (25h) days each map to exactly one LocalDate cycle.
     */
    fun computeCycleKey(trustedUtcMs: Long, zoneId: String, resetHour: Int): String {
        val zone = runCatching { ZoneId.of(zoneId) }.getOrElse { ZoneId.of("UTC") }
        val safeHour = resetHour.coerceIn(0, 23)
        val zoned = Instant.ofEpochMilli(trustedUtcMs).atZone(zone)
        val cycleDate = if (zoned.hour < safeHour) {
            zoned.toLocalDate().minusDays(1)
        } else {
            zoned.toLocalDate()
        }
        return "${cycleDate}_H${safeHour}_${zone.id}"
    }

    /** When the cycle containing [trustedUtcMs] ends, which is the next daily reset. */
    fun nextResetUtcMs(trustedUtcMs: Long, zoneId: String, resetHour: Int): Long {
        val zone = runCatching { ZoneId.of(zoneId) }.getOrElse { ZoneId.of("UTC") }
        val safeHour = resetHour.coerceIn(0, 23)
        val zoned = Instant.ofEpochMilli(trustedUtcMs).atZone(zone)
        val resetDate = if (zoned.hour < safeHour) zoned.toLocalDate() else zoned.toLocalDate().plusDays(1)
        return resetDate.atTime(safeHour, 0).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * Single gate for all rule mutations (tightening is instant; loosening requires authGranted = true).
     */
    fun authorizeLoosening(
        existing: LockRuleEntity?,
        proposed: LockRuleEntity,
        authGranted: Boolean
    ): PolicyMutationResult {
        if (existing == null) {
            return PolicyMutationResult.Allowed(proposed, isTightening = true)
        }

        val looseningReasons = mutableListOf<String>()

        if (existing.enabled && !proposed.enabled) {
            looseningReasons += "DISABLE_RULE"
        }
        if (proposed.dailyBudgetMs > existing.dailyBudgetMs) {
            looseningReasons += "INCREASE_DAILY_BUDGET"
        }
        if (existing.maxSessionMs > 0L && (proposed.maxSessionMs == 0L || proposed.maxSessionMs > existing.maxSessionMs)) {
            looseningReasons += "RELAX_MAX_SESSION"
        }
        if (proposed.cooldownMinutes < existing.cooldownMinutes) {
            looseningReasons += "DECREASE_COOLDOWN"
        }
        if (proposed.gapForgivenessMs > existing.gapForgivenessMs) {
            looseningReasons += "INCREASE_GAP_FORGIVENESS"
        }
        if (!existing.rolloverEnabled && proposed.rolloverEnabled) {
            looseningReasons += "ENABLE_ROLLOVER"
        }
        if (existing.strictMode && !proposed.strictMode) {
            looseningReasons += "DISABLE_STRICT_MODE"
        }
        if (proposed.resetHour < existing.resetHour) {
            looseningReasons += "EARLIER_RESET_HOUR"
        } else if (proposed.resetHour > existing.resetHour) {
            looseningReasons += "LATER_RESET_HOUR"
        }
        if (proposed.zoneId != existing.zoneId) {
            looseningReasons += "CHANGE_TIMEZONE"
        }
        // Either way some day of the week gets more time.
        if (proposed.weekendOnly != existing.weekendOnly) {
            looseningReasons += "CHANGE_WEEKEND_PLAN"
        }

        return if (looseningReasons.isEmpty()) {
            PolicyMutationResult.Allowed(proposed, isTightening = true)
        } else if (authGranted) {
            PolicyMutationResult.Allowed(proposed, isTightening = false)
        } else {
            PolicyMutationResult.Denied("AUTH_REQUIRED", looseningReasons)
        }
    }

    /**
     * Merge-only backup restore check: refuses to weaken or disable any active rule without auth.
     */
    fun authorizeBackupMerge(
        existingRules: Map<String, LockRuleEntity>,
        importedRules: List<LockRuleEntity>,
        authGranted: Boolean
    ): PolicyMutationResult {
        for (imported in importedRules) {
            val current = existingRules[imported.ruleId]
            val check = authorizeLoosening(current, imported, authGranted)
            if (check is PolicyMutationResult.Denied) {
                return check
            }
        }
        val first = importedRules.firstOrNull()
            ?: return PolicyMutationResult.Denied("EMPTY_IMPORT", listOf("NO_RULES"))
        return PolicyMutationResult.Allowed(first, isTightening = true)
    }

    /**
     * Updates the ('*', -1) union pool usage row without double-counting overlapping time.
     */
    fun addUnionPoolDelta(
        currentUnion: LockPoolUsageEntity?,
        ruleId: String,
        cycleKey: String,
        deltaMs: Long,
        nowUtcMs: Long
    ): LockPoolUsageEntity {
        val safeDelta = deltaMs.coerceAtLeast(0L)
        val baseUsed = currentUnion?.usedMs ?: 0L
        return LockPoolUsageEntity(
            ruleId = ruleId,
            cycleKey = cycleKey,
            packageName = UNION_PACKAGE,
            userSerial = UNION_USER_SERIAL,
            usedMs = baseUsed + safeDelta,
            saveGraceUsed = currentUnion?.saveGraceUsed ?: false,
            lastUpdatedUtc = nowUtcMs,
            saveGraceBudgetMs = currentUnion?.saveGraceBudgetMs ?: 0L
        )
    }
}

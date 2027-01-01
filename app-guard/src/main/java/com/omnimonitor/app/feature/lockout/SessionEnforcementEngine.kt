package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity

enum class EnforcementAction {
    NONE,
    WARNING_10M,
    WARNING_5M,
    WARNING_1M,
    WARNING_SUPPRESSED_PILL_ONLY,
    SAVE_GRACE_ACTIVE,
    LOCKED_BUDGET_EXHAUSTED,
    LOCKED_SESSION_COOLDOWN
}

data class SessionTickInput(
    val rule: LockRuleEntity,
    val poolUsage: LockPoolUsageEntity?,
    val visiblePackages: Set<String>,
    val lockedMembers: Set<String>,
    val isInteractive: Boolean,
    val isKeyguardLocked: Boolean,
    val interruptionFilter: Int,
    val continuousSessionMs: Long,
    val gapSinceLastActiveMs: Long,
    val cooldownActive: Boolean,
    val deltaMs: Long,
    val phoneLeftIdle: Boolean = false,
    val callActive: Boolean = false
)

data class SessionTickResult(
    val action: EnforcementAction,
    val triggeringPackage: String?,
    val pauseCounting: Boolean,
    val resetContinuousSession: Boolean,
    val startCooldown: Boolean,
    val remainingBudgetMs: Long,
    val warningMinutesLeft: Int? = null,
    val isSessionWarning: Boolean = false,
    /** Time until the next break. Long.MAX_VALUE when the rule has no breaks. */
    val sessionRemainingMs: Long = Long.MAX_VALUE
) {
    /** Time until the app is closed, by the daily limit or by a break. */
    val playableMs: Long get() = minOf(remainingBudgetMs, sessionRemainingMs)
}

object SaveGrace {
    const val MIN_GRANT_STEP_MS = 5L * 60_000L

    fun isLeft(poolUsage: LockPoolUsageEntity?, effectiveBudgetMs: Long): Boolean {
        if (effectiveBudgetMs <= 0L) return false
        if (poolUsage == null || !poolUsage.saveGraceUsed) return true
        return poolUsage.saveGraceBudgetMs > 0L && effectiveBudgetMs >= poolUsage.saveGraceBudgetMs + MIN_GRANT_STEP_MS
    }

    /** How much of the two minutes is left, or 0 when the time is not used up yet or the app must close now. */
    fun leftMs(poolUsage: LockPoolUsageEntity?, usedMs: Long, effectiveBudgetMs: Long): Long {
        if (usedMs < effectiveBudgetMs || !isLeft(poolUsage, effectiveBudgetMs)) return 0L
        return (effectiveBudgetMs + SessionEnforcementEngine.SAVE_GRACE_MS - usedMs).coerceAtLeast(0L)
    }

    /** Remembers the highest limit that had its two minutes: lowering and raising a limit must not earn them again. */
    fun markUsed(poolUsage: LockPoolUsageEntity, effectiveBudgetMs: Long) = poolUsage.copy(
        saveGraceUsed = true,
        saveGraceBudgetMs = maxOf(poolUsage.saveGraceBudgetMs, effectiveBudgetMs)
    )
}

object SessionEnforcementEngine {
    const val SAVE_GRACE_MS = 120_000L // 2 minutes

    fun isDndActive(interruptionFilter: Int): Boolean {
        return interruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE ||
            interruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALARMS ||
            interruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY
    }

    fun evaluateTick(input: SessionTickInput): SessionTickResult {
        val visibleLocked = input.visiblePackages.firstOrNull { it in input.lockedMembers }
        val pauseCounting = !input.isInteractive ||
            input.isKeyguardLocked ||
            visibleLocked == null ||
            input.phoneLeftIdle ||
            input.callActive

        val usedMs = input.poolUsage?.usedMs ?: 0L
        val effectiveUsed = if (pauseCounting) usedMs else usedMs + input.deltaMs.coerceAtLeast(0L)
        val remaining = (input.rule.dailyBudgetMs - effectiveUsed).coerceAtLeast(0L)

        if (visibleLocked == null) {
            val resetGap = input.gapSinceLastActiveMs > input.rule.gapForgivenessMs
            return SessionTickResult(
                action = EnforcementAction.NONE,
                triggeringPackage = null,
                pauseCounting = true,
                resetContinuousSession = resetGap,
                startCooldown = false,
                remainingBudgetMs = remaining
            )
        }

        if (pauseCounting) {
            if (input.phoneLeftIdle && input.isInteractive && !input.isKeyguardLocked && !input.callActive) {
                if (input.cooldownActive) {
                    return SessionTickResult(
                        action = EnforcementAction.LOCKED_SESSION_COOLDOWN,
                        triggeringPackage = visibleLocked,
                        pauseCounting = true,
                        resetContinuousSession = false,
                        startCooldown = false,
                        remainingBudgetMs = remaining
                    )
                }
                if (input.rule.dailyBudgetMs <= 0L ||
                    (effectiveUsed >= input.rule.dailyBudgetMs &&
                        SaveGrace.leftMs(input.poolUsage, effectiveUsed, input.rule.dailyBudgetMs) <= 0L)
                ) {
                    return SessionTickResult(
                        action = EnforcementAction.LOCKED_BUDGET_EXHAUSTED,
                        triggeringPackage = visibleLocked,
                        pauseCounting = true,
                        resetContinuousSession = false,
                        startCooldown = false,
                        remainingBudgetMs = 0L
                    )
                }
            }
            return SessionTickResult(
                action = EnforcementAction.NONE,
                triggeringPackage = visibleLocked,
                pauseCounting = true,
                resetContinuousSession = false,
                startCooldown = false,
                remainingBudgetMs = remaining
            )
        }

        if (input.cooldownActive) {
            return SessionTickResult(
                action = EnforcementAction.LOCKED_SESSION_COOLDOWN,
                triggeringPackage = visibleLocked,
                pauseCounting = false,
                resetContinuousSession = false,
                startCooldown = false,
                remainingBudgetMs = remaining
            )
        }

        // Check continuous session limit (with gap forgiveness already applied by caller)
        val resetAfterGap = input.gapSinceLastActiveMs > input.rule.gapForgivenessMs
        val nextSessionMs = if (resetAfterGap) {
            input.deltaMs.coerceAtLeast(0L)
        } else {
            input.continuousSessionMs + input.deltaMs.coerceAtLeast(0L)
        }

        if (input.rule.maxSessionMs > 0L && nextSessionMs >= input.rule.maxSessionMs) {
            return SessionTickResult(
                action = EnforcementAction.LOCKED_SESSION_COOLDOWN,
                triggeringPackage = visibleLocked,
                pauseCounting = false,
                resetContinuousSession = true,
                startCooldown = true,
                remainingBudgetMs = remaining
            )
        }

        // Check daily budget exhaustion & durable 2-min save grace (renewed when budget grows by >= 5m)
        if (effectiveUsed >= input.rule.dailyBudgetMs) {
            val inGraceWindow = SaveGrace.leftMs(input.poolUsage, effectiveUsed, input.rule.dailyBudgetMs) > 0L
            val graceAction = if (inGraceWindow) {
                EnforcementAction.SAVE_GRACE_ACTIVE
            } else {
                EnforcementAction.LOCKED_BUDGET_EXHAUSTED
            }
            return SessionTickResult(
                action = graceAction,
                triggeringPackage = visibleLocked,
                pauseCounting = false,
                resetContinuousSession = resetAfterGap,
                startCooldown = false,
                remainingBudgetMs = 0L
            )
        }

        // DND-aware 10/5/1-min warnings for whichever ends sooner: daily budget or continuous session.
        val sessionRemaining = if (input.rule.maxSessionMs > 0L) {
            (input.rule.maxSessionMs - nextSessionMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val warningHorizonMs = minOf(remaining, sessionRemaining)
        val isSessionWarning = sessionRemaining < remaining

        val minsLeft = when {
            warningHorizonMs <= 60_000L -> 1
            warningHorizonMs <= 300_000L -> 5
            // Opened with 6 minutes left: the 5 minute cue follows right away, so this one would only be noise.
            warningHorizonMs in 360_001L..600_000L -> 10
            else -> null
        }

        val action = when (minsLeft) {
            null -> EnforcementAction.NONE
            else -> if (isDndActive(input.interruptionFilter)) {
                EnforcementAction.WARNING_SUPPRESSED_PILL_ONLY
            } else {
                when (minsLeft) {
                    1 -> EnforcementAction.WARNING_1M
                    5 -> EnforcementAction.WARNING_5M
                    else -> EnforcementAction.WARNING_10M
                }
            }
        }

        return SessionTickResult(
            action = action,
            triggeringPackage = visibleLocked,
            pauseCounting = false,
            resetContinuousSession = resetAfterGap,
            startCooldown = false,
            remainingBudgetMs = remaining,
            warningMinutesLeft = minsLeft,
            isSessionWarning = minsLeft != null && isSessionWarning,
            sessionRemainingMs = sessionRemaining
        )
    }
}

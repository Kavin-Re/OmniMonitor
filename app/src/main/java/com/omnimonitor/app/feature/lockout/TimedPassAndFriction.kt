package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockTimerEntity

object TimedPassAndFriction {
    const val BREAK_GLASS_DURATION_MS = 86_400_000L // 24 hours
    const val ASYMMETRIC_HOLD_REQUIRED_MS = 10_000L
    const val REQUIRED_LOOSENING_PHRASE = "I CHOOSE TO LOOSEN THIS RULE"

    fun createTimedPass(
        ruleId: String,
        durationMinutes: Int,
        nowUtcMs: Long,
        bootId: String
    ): LockTimerEntity {
        val boundedMs = durationMinutes.coerceIn(5, 120) * 60_000L
        return LockTimerEntity(
            timerKey = "$ruleId:PASS:$nowUtcMs",
            ruleId = ruleId,
            packageName = LockPolicyEngine.UNION_PACKAGE,
            userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            timerType = "PASS",
            startedAtUtc = nowUtcMs,
            expiresAtUtc = nowUtcMs + boundedMs,
            lastActiveElapsedMs = 0L,
            bootId = bootId,
            active = true
        )
    }

    fun createBreakGlassTimer(
        ruleId: String,
        nowUtcMs: Long,
        bootId: String
    ): LockTimerEntity {
        return LockTimerEntity(
            timerKey = "$ruleId:BREAK_GLASS",
            ruleId = ruleId,
            packageName = LockPolicyEngine.UNION_PACKAGE,
            userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            timerType = "BREAK_GLASS",
            startedAtUtc = nowUtcMs,
            expiresAtUtc = nowUtcMs + BREAK_GLASS_DURATION_MS,
            lastActiveElapsedMs = 0L,
            bootId = bootId,
            active = true
        )
    }

    fun verifyAsymmetricFriction(
        heldDurationMs: Long,
        typedPhrase: String,
        totpVerified: Boolean
    ): Boolean {
        return heldDurationMs >= ASYMMETRIC_HOLD_REQUIRED_MS &&
            typedPhrase.trim().equals(REQUIRED_LOOSENING_PHRASE, ignoreCase = false) &&
            totpVerified
    }
}

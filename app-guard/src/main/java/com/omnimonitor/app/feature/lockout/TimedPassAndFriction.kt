package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockTimerEntity

object TimedPassAndFriction {
    val PASS_MINUTES = 1..240
    const val BREAK_GLASS_DURATION_MS = 86_400_000L // 24 hours
    const val ASYMMETRIC_HOLD_REQUIRED_MS = 10_000L
    const val REQUIRED_LOOSENING_PHRASE = "I CHOOSE TO LOOSEN THIS RULE"

    private fun safeElapsed(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)

    fun createTimedPass(
        ruleId: String,
        durationMinutes: Int,
        nowUtcMs: Long,
        bootId: String,
        nowElapsedMs: Long = safeElapsed()
    ): LockTimerEntity {
        val boundedMs = durationMinutes.coerceIn(PASS_MINUTES) * 60_000L
        return LockTimerEntity(
            timerKey = "$ruleId:PASS:$nowUtcMs",
            ruleId = ruleId,
            packageName = LockPolicyEngine.UNION_PACKAGE,
            userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            timerType = "PASS",
            startedAtUtc = nowUtcMs,
            expiresAtUtc = nowUtcMs + boundedMs,
            lastActiveElapsedMs = if (nowElapsedMs > 0L) nowElapsedMs + boundedMs else 0L,
            bootId = bootId,
            active = true
        )
    }

    fun createAppScopedPass(
        ruleId: String,
        packageName: String,
        durationMinutes: Int,
        nowUtcMs: Long,
        bootId: String,
        nowElapsedMs: Long = safeElapsed()
    ): LockTimerEntity {
        val boundedMs = durationMinutes.coerceIn(PASS_MINUTES) * 60_000L
        return LockTimerEntity(
            timerKey = "$ruleId:APP_PASS:$packageName:$nowUtcMs",
            ruleId = ruleId,
            packageName = packageName,
            userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            timerType = "APP_PASS",
            startedAtUtc = nowUtcMs,
            expiresAtUtc = nowUtcMs + boundedMs,
            lastActiveElapsedMs = if (nowElapsedMs > 0L) nowElapsedMs + boundedMs else 0L,
            bootId = bootId,
            active = true
        )
    }

    fun createBreakGlassTimer(
        ruleId: String,
        nowUtcMs: Long,
        bootId: String,
        nowElapsedMs: Long = safeElapsed()
    ): LockTimerEntity {
        return LockTimerEntity(
            timerKey = "$ruleId:BREAK_GLASS",
            ruleId = ruleId,
            packageName = LockPolicyEngine.UNION_PACKAGE,
            userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            timerType = "BREAK_GLASS",
            startedAtUtc = nowUtcMs,
            expiresAtUtc = nowUtcMs + BREAK_GLASS_DURATION_MS,
            lastActiveElapsedMs = if (nowElapsedMs > 0L) nowElapsedMs + BREAK_GLASS_DURATION_MS else 0L,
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

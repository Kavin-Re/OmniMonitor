package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TotpChallengeOutcome(
    val authorized: Boolean,
    val usedRecoveryCode: Boolean = false,
    val message: String,
    /** The code came from the right authenticator but was used before or is off by a step. Not a guess. */
    val genuineCode: Boolean = false
)

object TotpVerificationService {
    private val checks = Mutex()

    /**
     * Checks local Shared-Device Parent PIN first (if configured), then falls back to
     * RFC 6238 TOTP / single-use recovery code verification.
     */
    suspend fun verifyWithPinOrTotp(
        context: android.content.Context,
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long,
        elapsedRealtimeMs: Long,
        secretUnwrapper: (TotpConfigEntity) -> ByteArray = { TotpEngine.unwrapSecretWithKeystore(it) }
    ): TotpChallengeOutcome {
        val outcome = checks.withLock { checkPinOrTotp(context, dao, candidate, nowUtcMs, elapsedRealtimeMs, secretUnwrapper) }
        if (outcome.authorized) {
            if (outcome.genuineCode) TrustedTimeClock.confirmAtLeast(context, TrustedTimeClock.codeCheckTime(nowUtcMs) - 30_000L)
            // The owner just proved who they are, so a key invalidated by a new fingerprint may be replaced.
            com.omnimonitor.app.core.security.AppLockGuard.resetOwnerBiometricKeyIfInvalidated()
        }
        return outcome
    }

    private suspend fun checkPinOrTotp(
        context: android.content.Context,
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long,
        elapsedRealtimeMs: Long,
        secretUnwrapper: (TotpConfigEntity) -> ByteArray
    ): TotpChallengeOutcome {
        val trimmed = candidate.trim()
        if (!ParentCommandEngine.hasLocalParentPin(context)) {
            return verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
        }
        if (looksLikeRecoveryCode(trimmed)) {
            // A PIN has no dash and at most 8 digits, so this never counts as a wrong PIN and works while PINs are locked.
            val outcome = verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
            if (outcome.authorized) ParentCommandEngine.resetLocalPinFailures(context)
            return outcome
        }
        val pin = ParentCommandEngine.verifyLocalParentPinWithGuard(
            context, trimmed, nowUtcMs, elapsedRealtimeMs, countFailure = false
        )
        if (pin.authorized) return TotpChallengeOutcome(authorized = true, message = pin.message)
        val config = dao.getTotpConfig()
        if (config != null && config.enabled && trimmed.length == config.digits) {
            val outcome = verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
            if (outcome.authorized) ParentCommandEngine.resetLocalPinFailures(context)
            if (outcome.authorized || outcome.genuineCode) return outcome
        }
        // Nothing matched: count one wrong PIN.
        val counted = ParentCommandEngine.verifyLocalParentPinWithGuard(context, trimmed, nowUtcMs, elapsedRealtimeMs)
        return TotpChallengeOutcome(authorized = false, message = counted.message)
    }

    private fun looksLikeRecoveryCode(candidate: String): Boolean = '-' in candidate || candidate.length > 8

    /**
     * Verifies a 6/8-digit TOTP code OR a single-use 80-bit recovery code,
     * persisting replay guard (lastAcceptedStep), escalating brute-force lockout,
     * and recovery code consumption in LockDao.
     */
    suspend fun verifyAndPersist(
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long,
        elapsedRealtimeMs: Long,
        bootId: String = "runtime",
        secretUnwrapper: (TotpConfigEntity) -> ByteArray = { TotpEngine.unwrapSecretWithKeystore(it) }
    ): TotpChallengeOutcome {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) {
            return TotpChallengeOutcome(authorized = false, message = "Enter TOTP or recovery code")
        }

        val config = dao.getTotpConfig()
        if (config != null && nowUtcMs < config.lockoutUntilUtc) {
            val waitSec = ((config.lockoutUntilUtc - nowUtcMs) / 1000L).coerceAtLeast(1L)
            return TotpChallengeOutcome(
                authorized = false,
                message = "Brute-force lockout active: wait ${waitSec}s"
            )
        }

        // Check single-use 80-bit recovery codes BEFORE TOTP config check so recovery works even if TOTP config is missing/corrupted.
        if (looksLikeRecoveryCode(trimmed)) {
            val unused = dao.getUnusedRecoveryCodes()
            val matched = unused.firstOrNull { TotpEngine.matchesRecoveryCode(trimmed, it) }
            if (matched != null) {
                dao.markRecoveryCodeUsed(matched.id, nowUtcMs)
                if (config != null) {
                    dao.upsertTotpConfig(config.copy(failedAttempts = 0, lockoutUntilUtc = 0L, updatedAtUtc = nowUtcMs))
                }
                dao.insertLockEvent(
                    LockEventEntity(
                        timestampUtc = nowUtcMs,
                        elapsedRealtimeMs = elapsedRealtimeMs,
                        bootId = bootId,
                        ruleId = null,
                        packageName = null,
                        userSerial = null,
                        eventType = "RECOVERY_CODE_USED",
                        detail = "Single-use recovery code #${matched.id} consumed",
                        metadataJson = null
                    )
                )
                return TotpChallengeOutcome(authorized = true, usedRecoveryCode = true, message = "Recovery code accepted")
            }
        }

        if (config == null || !config.enabled) {
            return TotpChallengeOutcome(authorized = false, message = "TOTP not configured")
        }

        val secret = runCatching { secretUnwrapper(config) }.getOrNull()
            ?: return TotpChallengeOutcome(authorized = false, message = "Keystore unwrap failed")

        val algo = if (config.algorithm == "SHA256") TotpAlgorithm.SHA256 else TotpAlgorithm.SHA1
        // Codes follow the real time, while the lockout above stays on the trusted time that nobody can move.
        val codeTimeUtcMs = TrustedTimeClock.codeCheckTime(nowUtcMs)
        val res = TotpEngine.verifyWithGuards(
            secret = secret,
            candidateCode = trimmed,
            nowUtcMs = codeTimeUtcMs,
            lastAcceptedStep = config.lastAcceptedStep,
            failedAttempts = config.failedAttempts,
            lockoutUntilUtc = 0L,
            periodSeconds = config.periodSeconds,
            digits = config.digits,
            algorithm = algo,
            allowClockRollbackReset = runCatching { TrustedTimeClock.now().isNetworkSynced }.getOrDefault(false)
        )

        return when (res) {
            is TotpVerifyResult.Accepted -> {
                dao.upsertTotpConfig(
                    config.copy(
                        lastAcceptedStep = res.step,
                        failedAttempts = 0,
                        lockoutUntilUtc = 0L,
                        updatedAtUtc = nowUtcMs
                    )
                )
                TotpChallengeOutcome(authorized = true, message = "TOTP accepted", genuineCode = true)
            }
            is TotpVerifyResult.ReplayRejected -> {
                TotpChallengeOutcome(authorized = false, message = "Code already used for this 30s window (wait for next code)", genuineCode = true)
            }
            is TotpVerifyResult.ClockSkewHint -> {
                TotpChallengeOutcome(authorized = false, message = "Clock skew detected (${res.deltaSteps} step). Check authenticator time.", genuineCode = true)
            }
            is TotpVerifyResult.BruteForceLocked -> {
                val waitSec = ((res.lockoutUntilUtc - nowUtcMs) / 1000L).coerceAtLeast(1L)
                TotpChallengeOutcome(authorized = false, message = "Locked for ${waitSec}s due to failed attempts")
            }
            is TotpVerifyResult.Invalid -> {
                val lockoutUntilUtc = if (res.lockoutUntilUtc > 0L) res.lockoutUntilUtc - (codeTimeUtcMs - nowUtcMs) else 0L
                dao.upsertTotpConfig(
                    config.copy(
                        failedAttempts = res.failedAttempts,
                        lockoutUntilUtc = lockoutUntilUtc,
                        updatedAtUtc = nowUtcMs
                    )
                )
                if (lockoutUntilUtc > nowUtcMs) {
                    dao.insertLockEvent(
                        LockEventEntity(
                            timestampUtc = nowUtcMs,
                            elapsedRealtimeMs = elapsedRealtimeMs,
                            bootId = bootId,
                            ruleId = null,
                            packageName = null,
                            userSerial = null,
                            eventType = "TOTP_BRUTE_FORCE_LOCKOUT",
                            detail = "Failed attempts=${res.failedAttempts}",
                            metadataJson = null
                        )
                    )
                }
                TotpChallengeOutcome(
                    authorized = false,
                    message = if (lockoutUntilUtc > nowUtcMs) {
                        "Invalid code (${res.failedAttempts} fails) — locked out"
                    } else {
                        "Invalid code (attempt ${res.failedAttempts})"
                    }
                )
            }
        }
    }
}

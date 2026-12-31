package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity

data class TotpChallengeOutcome(
    val authorized: Boolean,
    val usedRecoveryCode: Boolean = false,
    val message: String
)

object TotpVerificationService {
    /**
     * Checks local Shared-Device Parent PIN first (if configured), then falls back to
     * RFC 6238 TOTP / single-use recovery code verification.
     */
    suspend fun verifyWithPinOrTotp(
        context: android.content.Context,
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long,
        elapsedRealtimeMs: Long
    ): TotpChallengeOutcome {
        val outcome = checkPinOrTotp(context, dao, candidate, nowUtcMs, elapsedRealtimeMs)
        if (outcome.authorized) {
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
        elapsedRealtimeMs: Long
    ): TotpChallengeOutcome {
        if (ParentCommandEngine.hasLocalParentPin(context)) {
            val pinRes = ParentCommandEngine.verifyLocalParentPinWithGuard(context, candidate, nowUtcMs)
            if (pinRes.authorized) {
                return TotpChallengeOutcome(authorized = true, message = pinRes.message)
            }
            if (pinRes.lockoutUntilUtc > nowUtcMs) {
                return TotpChallengeOutcome(authorized = false, message = pinRes.message)
            }
            val cfg = dao.getTotpConfig()
            if (cfg == null || !cfg.enabled) {
                val trimmed = candidate.trim()
                if ('-' in trimmed || trimmed.length > 8) {
                    val matched = dao.getUnusedRecoveryCodes().firstOrNull { TotpEngine.matchesRecoveryCode(trimmed, it) }
                    if (matched != null) {
                        dao.markRecoveryCodeUsed(matched.id, nowUtcMs)
                        dao.insertLockEvent(
                            LockEventEntity(
                                timestampUtc = nowUtcMs,
                                elapsedRealtimeMs = elapsedRealtimeMs,
                                bootId = "runtime",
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
                return TotpChallengeOutcome(authorized = false, message = pinRes.message)
            }
        }
        return verifyAndPersist(dao, candidate, nowUtcMs, elapsedRealtimeMs)
    }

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
        if ('-' in trimmed || trimmed.length > 8) {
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
        val res = TotpEngine.verifyWithGuards(
            secret = secret,
            candidateCode = trimmed,
            nowUtcMs = nowUtcMs,
            lastAcceptedStep = config.lastAcceptedStep,
            failedAttempts = config.failedAttempts,
            lockoutUntilUtc = config.lockoutUntilUtc,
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
                TotpChallengeOutcome(authorized = true, message = "TOTP accepted")
            }
            is TotpVerifyResult.ReplayRejected -> {
                TotpChallengeOutcome(authorized = false, message = "Code already used for this 30s window (wait for next code)")
            }
            is TotpVerifyResult.ClockSkewHint -> {
                TotpChallengeOutcome(authorized = false, message = "Clock skew detected (${res.deltaSteps} step). Check authenticator time.")
            }
            is TotpVerifyResult.BruteForceLocked -> {
                val waitSec = ((res.lockoutUntilUtc - nowUtcMs) / 1000L).coerceAtLeast(1L)
                TotpChallengeOutcome(authorized = false, message = "Locked for ${waitSec}s due to failed attempts")
            }
            is TotpVerifyResult.Invalid -> {
                dao.upsertTotpConfig(
                    config.copy(
                        failedAttempts = res.failedAttempts,
                        lockoutUntilUtc = res.lockoutUntilUtc,
                        updatedAtUtc = nowUtcMs
                    )
                )
                if (res.lockoutUntilUtc > nowUtcMs) {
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
                    message = if (res.lockoutUntilUtc > nowUtcMs) {
                        "Invalid code (${res.failedAttempts} fails) — locked out"
                    } else {
                        "Invalid code (attempt ${res.failedAttempts})"
                    }
                )
            }
        }
    }
}

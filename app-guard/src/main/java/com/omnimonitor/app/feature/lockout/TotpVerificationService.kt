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
    val genuineCode: Boolean = false,
    /** What was typed, when it was right. */
    val method: UnlockMethod? = null,
    /** A wrong code that was really checked. Nothing is checked while entry is paused. */
    val wrongGuess: Boolean = false,
    /** Set by [TotpVerificationService.verifyWithPinOrTotp]. Pass it on with everything that is given because of it. */
    val unlock: ParentUnlock? = null
)

object TotpVerificationService {
    private val checks = Mutex()

    /** Changes to the authenticator's row wait for a running check, which would write its old copy back otherwise. */
    internal suspend fun <T> whileNobodyUnlocks(change: suspend () -> T): T = checks.withLock { change() }

    /** Authenticator apps show "123 456", and some copy it like that. */
    internal fun withoutSpaces(code: String): String = code.filterNot(Char::isWhitespace)

    /**
     * Checks local Shared-Device Parent PIN first (if configured), then falls back to
     * RFC 6238 TOTP / single-use recovery code verification.
     *
     * Every door of the app comes through here, so each accepted or wrong code is written down here and nowhere else.
     * [action] says in the activity list what was opened. [isReview] is for the page that shows that list.
     */
    suspend fun verifyWithPinOrTotp(
        context: android.content.Context,
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long,
        elapsedRealtimeMs: Long,
        action: String = "Parent page opened",
        isReview: Boolean = false,
        secretUnwrapper: (TotpConfigEntity) -> ByteArray = { TotpEngine.unwrapSecretWithKeystore(it) }
    ): TotpChallengeOutcome {
        val checked = checks.withLock { checkPinOrTotp(context, dao, candidate, nowUtcMs, elapsedRealtimeMs, secretUnwrapper) }
        val unlock = checked.method?.takeIf { checked.authorized }?.let { ParentUnlock(it, nowUtcMs) }
        val outcome = checked.copy(unlock = unlock)
        if (unlock != null) ParentAuditTracker.onCodeAccepted(context, dao, unlock, action, isReview)
        else if (outcome.wrongGuess) ParentAuditTracker.onWrongCode(dao, nowUtcMs)
        if (outcome.authorized) {
            TamperTimeout.clear()
            ShortsBreak.clear()
            if (outcome.genuineCode) TrustedTimeClock.confirmAtLeast(context, TrustedTimeClock.codeCheckTime(nowUtcMs) - 30_000L)
            // The owner just proved who they are, so a key invalidated by a new fingerprint may be replaced.
            // The new finger may be a child's, though, so fingerprints stay off until the owner turns them on again.
            if (com.omnimonitor.app.core.security.AppLockGuard.resetOwnerBiometricKeyIfInvalidated()) {
                ParentModeManager.setChildSharesFingerprint(context, true)
            }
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
        val trimmed = withoutSpaces(candidate)
        // An empty field is not a guess. Counting it would let a few idle taps lock the owner out.
        if (trimmed.isEmpty()) return TotpChallengeOutcome(authorized = false, message = ENTER_CODE)
        if (!ParentCommandEngine.hasLocalParentPin(context)) {
            return verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
        }
        if (looksLikeRecoveryCode(trimmed)) {
            // A PIN has no dash and at most 8 digits, so this never counts as a wrong PIN and works while PINs are locked.
            val outcome = verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
            if (outcome.authorized) ParentCommandEngine.resetLocalPinFailures(context)
            return outcome.copy(wrongGuess = false)
        }
        val pin = ParentCommandEngine.verifyLocalParentPinWithGuard(
            context, trimmed, nowUtcMs, elapsedRealtimeMs, countFailure = false
        )
        if (pin.authorized) return TotpChallengeOutcome(authorized = true, message = pin.message, method = UnlockMethod.PIN)
        val config = dao.getTotpConfig()
        var wrongAuthenticatorCode = false
        var authenticatorPauseMs = 0L
        if (config != null && config.enabled && trimmed.length == config.digits) {
            val outcome = verifyAndPersist(dao, trimmed, nowUtcMs, elapsedRealtimeMs, secretUnwrapper = secretUnwrapper)
            if (outcome.authorized) ParentCommandEngine.resetLocalPinFailures(context)
            if (outcome.authorized || outcome.genuineCode) return outcome
            wrongAuthenticatorCode = outcome.wrongGuess
            authenticatorPauseMs = config.lockoutUntilUtc - nowUtcMs
        }
        // Nothing matched: count one wrong PIN.
        val counted = ParentCommandEngine.verifyLocalParentPinWithGuard(context, trimmed, nowUtcMs, elapsedRealtimeMs)
        // A right authenticator code is not checked during its pause, so "wrong PIN" alone would mislead.
        val message = if (authenticatorPauseMs > 0L && counted.lockoutUntilUtc <= 0L) {
            "That PIN did not match, and codes from the authenticator are paused for ${minutes(authenticatorPauseMs)}."
        } else counted.message
        // While PIN entry is paused, only the authenticator code was really checked.
        return TotpChallengeOutcome(
            authorized = false, message = message, wrongGuess = pin.lockoutUntilUtc <= 0L || wrongAuthenticatorCode
        )
    }

    private const val ENTER_CODE = "Enter your PIN or code."

    /** True for the PIN and the authenticator alike: a recovery code is checked before either pause. */
    internal fun paused(remainingMs: Long): String =
        "Entry is paused for ${minutes(remainingMs)}. A recovery code still works."

    private fun minutes(ms: Long): String {
        val minutes = ((ms + 59_999L) / 60_000L).coerceAtLeast(1L)
        return if (minutes == 1L) "1 minute" else "$minutes minutes"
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
        val trimmed = withoutSpaces(candidate)
        if (trimmed.isEmpty()) {
            return TotpChallengeOutcome(authorized = false, message = ENTER_CODE)
        }

        val config = dao.getTotpConfig()
        // Recovery codes come first. They have 80 bits, so guessing them is hopeless, and they are the owner's way in
        // when a child used up the attempts or the authenticator is broken.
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
                return TotpChallengeOutcome(authorized = true, usedRecoveryCode = true, message = "Recovery code accepted", method = UnlockMethod.RECOVERY)
            }
        }

        if (config != null && nowUtcMs < config.lockoutUntilUtc) {
            return TotpChallengeOutcome(authorized = false, message = paused(config.lockoutUntilUtc - nowUtcMs))
        }

        if (config == null || !config.enabled) {
            return TotpChallengeOutcome(authorized = false, message = "No PIN or authenticator is set up yet.")
        }

        val secret = runCatching { secretUnwrapper(config) }.getOrNull()
            ?: return TotpChallengeOutcome(authorized = false, message = "This phone cannot read the authenticator setup. Use a recovery code.")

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
                TotpChallengeOutcome(authorized = true, message = "TOTP accepted", genuineCode = true, method = UnlockMethod.TOTP)
            }
            is TotpVerifyResult.ReplayRejected -> {
                TotpChallengeOutcome(authorized = false, message = "That code was already used. Wait for the next one.", genuineCode = true)
            }
            is TotpVerifyResult.ClockSkewHint -> {
                TotpChallengeOutcome(authorized = false, message = "That code is from another moment. Wait for the next one, or check the time on both phones.", genuineCode = true)
            }
            is TotpVerifyResult.BruteForceLocked -> {
                TotpChallengeOutcome(authorized = false, message = paused(res.lockoutUntilUtc - nowUtcMs))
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
                    wrongGuess = true,
                    message = if (lockoutUntilUtc > nowUtcMs) {
                        "That code did not match. " + paused(lockoutUntilUtc - nowUtcMs)
                    } else {
                        "That code did not match. Try again."
                    }
                )
            }
        }
    }
}

package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Proof that the phone's owner entered a PIN, code or recovery code. It ends [TTL_MS] after the last touch, [MAX_MS] after
 * the code at the latest, and when the app leaves the screen. It lives in memory only and uses the monotonic clock.
 */
object OwnerSession {
    const val TTL_MS = 2 * 60_000L
    const val MAX_MS = 10 * 60_000L

    /** Touches come many times a second, and each new end time redraws the screen. */
    private const val EXTEND_STEP_MS = 5_000L

    private val _expiresAtElapsedMs = MutableStateFlow(0L)

    /** Elapsed-realtime moment the session ends, or 0 when there is none. */
    val expiresAtElapsedMs: StateFlow<Long> = _expiresAtElapsedMs.asStateFlow()

    @Volatile
    private var awaitingPickerResult = false

    @Volatile
    private var openedAtElapsedMs = 0L

    @Volatile
    private var openedWith: ParentUnlock? = null

    /** The code that opened this session, or null when there is none, as right after the first PIN was chosen. */
    val unlock: ParentUnlock? get() = openedWith.takeIf { isActive() }

    fun open(nowElapsedMs: Long = SystemClock.elapsedRealtime(), unlock: ParentUnlock? = null) {
        openedWith = unlock
        // A picker that never reported back must not keep this session open after the app is left.
        awaitingPickerResult = false
        openedAtElapsedMs = nowElapsedMs
        _expiresAtElapsedMs.value = nowElapsedMs + TTL_MS
    }

    /** The owner touched the unlocked screen. Without this the console would close in the middle of a change. */
    fun onTouched(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val current = _expiresAtElapsedMs.value
        if (!isActive(nowElapsedMs)) return
        val next = minOf(nowElapsedMs + TTL_MS, openedAtElapsedMs + MAX_MS)
        // Compared, so that a touch in the moment of "Lock" does not open the session again.
        if (next - current >= EXTEND_STEP_MS) _expiresAtElapsedMs.compareAndSet(current, next)
    }

    fun clear() {
        awaitingPickerResult = false
        openedWith = null
        _expiresAtElapsedMs.value = 0L
    }

    fun remainingMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long =
        // More than one TTL ahead is impossible for a session this process opened.
        (_expiresAtElapsedMs.value - nowElapsedMs).let { if (it in 1..TTL_MS) it else 0L }

    fun isActive(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean = remainingMs(nowElapsedMs) > 0L

    /**
     * A file picker or a system consent screen covers the app and stops it. Call this just before opening one the
     * owner asked for, or one of Android's settings pages, so its result still arrives in an unlocked app. The two-minute
     * limit keeps running, and a dark screen ends the session.
     */
    fun keepThroughPicker() {
        awaitingPickerResult = true
    }

    fun onPickerResult() {
        awaitingPickerResult = false
    }

    /** Call from the activity's onStop. A rotation is not leaving the app. */
    fun onHostStopped(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations && !awaitingPickerResult) clear()
    }
}

enum class TotpSetupResult { DONE, WRONG_CODE, NO_SAFE_STORAGE }

/**
 * Secrets that were just created and that the owner still has to write down. Kept outside the screen so that a
 * rotation or a trip to the authenticator app does not lose them. Show them only to an authorized owner.
 */
object OwnerSetupSecrets {
    private val _pendingTotpSecret = MutableStateFlow<String?>(null)

    /** A new TOTP secret that is not active yet. It replaces the old one only after a code from it is confirmed. */
    val pendingTotpSecret: StateFlow<String?> = _pendingTotpSecret.asStateFlow()

    private val _recoveryCodes = MutableStateFlow<List<String>>(emptyList())
    val recoveryCodes: StateFlow<List<String>> = _recoveryCodes.asStateFlow()

    private val _recoveryCodesKept = MutableStateFlow(false)

    /** True once the owner copied or saved the codes, or typed one of them. Only then may they go away. */
    val recoveryCodesKept: StateFlow<Boolean> = _recoveryCodesKept.asStateFlow()

    fun markRecoveryCodesKept() {
        _recoveryCodesKept.value = true
    }

    fun beginTotpSetup(): String =
        TotpEngine.encodeBase32(TotpEngine.generateSecretBytes(20)).also { _pendingTotpSecret.value = it }

    fun cancelTotpSetup() {
        _pendingTotpSecret.value = null
    }

    /** Makes the pending secret the active lock when [code] proves that the authenticator app has it. */
    suspend fun confirmTotpSetup(
        dao: LockDao,
        code: String,
        nowUtcMs: Long,
        wrapSecret: (ByteArray) -> Pair<String, String> = TotpEngine::wrapSecretAndReadBack
    ): TotpSetupResult = TotpVerificationService.whileNobodyUnlocks {
        val pending = _pendingTotpSecret.value ?: return@whileNobodyUnlocks TotpSetupResult.WRONG_CODE
        val secret = TotpEngine.decodeBase32(pending)
        val result = TotpEngine.verifyWithGuards(
            secret = secret,
            candidateCode = TotpVerificationService.withoutSpaces(code),
            // The same time as for an unlock. The trusted time alone may be behind, and then every right code would fail.
            nowUtcMs = TrustedTimeClock.codeCheckTime(nowUtcMs),
            lastAcceptedStep = -1L,
            failedAttempts = 0,
            lockoutUntilUtc = 0L
        )
        if (result !is TotpVerifyResult.Accepted) return@whileNobodyUnlocks TotpSetupResult.WRONG_CODE
        // Never stored in plain text. What worked before keeps working.
        val (encrypted, iv) = runCatching { wrapSecret(secret) }.getOrNull()
            ?: return@whileNobodyUnlocks TotpSetupResult.NO_SAFE_STORAGE
        val blocksScreenshots = dao.getTotpConfig()?.partnerMode ?: false
        dao.upsertTotpConfig(
            TotpConfigEntity(
                1, true, blocksScreenshots, "SHA1", 6, 30, TotpEngine.KEYSTORE_ALIAS, encrypted, iv, result.step, 0, 0L, nowUtcMs
            )
        )
        ensureRecoveryCodes(dao)
        _pendingTotpSecret.value = null
        TotpSetupResult.DONE
    }

    /** Reads the row again: a copy that a screen still holds could bring back a used code or an old secret. */
    suspend fun setPartnerMode(dao: LockDao, on: Boolean) = TotpVerificationService.whileNobodyUnlocks {
        dao.getTotpConfig()?.let { dao.upsertTotpConfig(it.copy(partnerMode = on)) }
    }

    /** Creates codes only when none are left, so codes that the owner already wrote down keep working. */
    suspend fun ensureRecoveryCodes(dao: LockDao) {
        if (dao.getUnusedRecoveryCodes().isEmpty()) createRecoveryCodes(dao)
    }

    /** Replaces all recovery codes and keeps the plain text for the owner to save. */
    suspend fun createRecoveryCodes(dao: LockDao) {
        val (plain, entities) = TotpEngine.generateRecoveryCodes(6)
        dao.replaceRecoveryCodes(entities)
        _recoveryCodesKept.value = false
        _recoveryCodes.value = plain
    }

    fun markRecoveryCodesSaved() {
        _recoveryCodes.value = emptyList()
        _recoveryCodesKept.value = false
    }
}

/** Decides when owner proof is needed and checks it. */
object OwnerAuth {
    /** True when there is something to unlock with. Without it, first-run setup must stay open. */
    suspend fun isCredentialConfigured(context: Context, dao: LockDao): Boolean =
        ParentCommandEngine.hasLocalParentPin(context) || dao.getTotpConfig()?.enabled == true

    /** True during an owner session, or on a phone that has no credential and is not a paired child phone. */
    suspend fun isAuthorized(
        context: Context,
        dao: LockDao,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        return OwnerSession.isActive(nowElapsedMs) || needsNoUnlock(context, dao)
    }

    /** True when there is nothing to check against: no PIN, no code, and not a child phone that has been paired. */
    suspend fun needsNoUnlock(context: Context, dao: LockDao): Boolean {
        if (isCredentialConfigured(context, dao)) return false
        val restricted = ChildModePolicy.isChildRestricted(
            ParentCommandEngine.getRole(context),
            DeviceOwnerEnforcer.isDeviceOwner(context)
        )
        return !(restricted && ParentCommandEngine.getPairedSecretBase32(context) != null)
    }

    /** Checks a PIN, TOTP code or recovery code, and opens an owner session when it is right. */
    suspend fun unlock(
        context: Context,
        dao: LockDao,
        candidate: String,
        nowUtcMs: Long = TrustedTimeClock.now().trustedUtcMs,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        isReview: Boolean = false
    ): TotpChallengeOutcome {
        val outcome = TotpVerificationService.verifyWithPinOrTotp(
            context, dao, candidate, nowUtcMs, nowElapsedMs, action = "Console unlocked", isReview = isReview
        )
        if (outcome.authorized) {
            OwnerSession.open(nowElapsedMs, outcome.unlock)
            recordEvent(dao, "OWNER_SESSION_OPENED", outcome.method?.label.orEmpty(), nowUtcMs, nowElapsedMs)
        }
        return outcome
    }

    /** Leaves a trace of each protected change in the lock history. */
    suspend fun recordEvent(
        dao: LockDao,
        eventType: String,
        detail: String,
        nowUtcMs: Long = TrustedTimeClock.now().trustedUtcMs,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtcMs,
                elapsedRealtimeMs = nowElapsedMs,
                bootId = "runtime",
                ruleId = null,
                packageName = null,
                userSerial = null,
                eventType = eventType,
                detail = detail.take(200),
                metadataJson = null
            )
        )
    }
}

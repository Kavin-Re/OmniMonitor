package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class DeviceRole {
    STANDALONE,
    ADULT_PARENT,
    CHILD_MANAGED
}

enum class ParentCommandType {
    SET_BUDGET,
    GRANT_PASS,
    LOCK_NOW,
    UNLOCK_ALL,
    SET_HOLIDAY_GRACE,
    RELEASE_DEVICE_OWNER,
    START_GUEST_VISIT,
    END_GUEST_VISIT,
    SET_ROLE_CHILD,
    OTA_UPDATE
}

data class SignedParentCommand(
    val type: ParentCommandType,
    val ruleId: String,
    val valueMinutes: Int,
    val sequence: Long,
    val issuedAtUtc: Long,
    val expiresAtUtc: Long,
    val signatureHex: String
) {
    fun toTokenString(): String {
        return "OMNI1|${type.name}|$ruleId|$valueMinutes|$sequence|$issuedAtUtc|$expiresAtUtc|$signatureHex"
    }
}

data class SignedChildRequest(
    val pairId: String,
    val requestedMinutes: Int,
    val reason: String,
    val sequence: Long,
    val issuedAtUtc: Long,
    val signatureHex: String
) {
    fun toTokenString(): String {
        return "OMNI_REQ1|$pairId|$requestedMinutes|$reason|$sequence|$issuedAtUtc|$signatureHex"
    }
}

data class SignedChildStatus(
    val pairId: String,
    val usedMinutes: Int,
    val budgetMinutes: Int,
    val isLocked: Boolean,
    val issuedAtUtc: Long,
    val signatureHex: String
) {
    fun toTokenString(): String {
        return "OMNI_STAT1|$pairId|$usedMinutes|$budgetMinutes|${if (isLocked) 1 else 0}|$issuedAtUtc|$signatureHex"
    }
}

data class SignedRestrictedApps(
    val pairId: String,
    val appsCsv: String,
    val issuedAtUtc: Long,
    val signatureHex: String
) {
    fun toTokenString(): String {
        return "OMNI_APPS1|$pairId|$appsCsv|$issuedAtUtc|$signatureHex"
    }
}

sealed interface CommandVerifyResult {
    data class Valid(val command: SignedParentCommand) : CommandVerifyResult
    data class Rejected(val reason: String) : CommandVerifyResult
}

object ParentCommandEngine {
    private const val PREFS = "omnimonitor_parent_child"
    private const val KEY_ALIAS = "omni_parent_pair_aes"
    private const val MAX_FUTURE_SKEW_MS = 60_000L
    private val RULE_ID_REGEX = Regex("^[a-zA-Z0-9_\\-]{1,48}$")

    fun sanitizeRuleId(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        return cleaned.take(48).ifEmpty { GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }
    }

    fun getRole(context: Context): DeviceRole {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("role", DeviceRole.STANDALONE.name)
        return runCatching { DeviceRole.valueOf(raw ?: DeviceRole.STANDALONE.name) }.getOrDefault(DeviceRole.STANDALONE)
    }

    fun setRole(context: Context, role: DeviceRole) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("role", role.name).apply()
    }

    fun getPairId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString("pair_id", null) ?: run {
            val created = java.util.UUID.randomUUID().toString().take(8).uppercase()
            prefs.edit().putString("pair_id", created).apply()
            created
        }
    }

    fun setPairId(context: Context, pairId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("pair_id", sanitizeRuleId(pairId)).apply()
    }

    fun getPairedSecretBase32(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wrapped = prefs.getString("paired_secret_b32_enc", null)
        if (wrapped != null) {
            decryptFromKeystore(wrapped)?.let { return it }
        }
        return prefs.getString("paired_secret_b32", null)
    }

    fun setPairedSecretBase32(context: Context, secretBase32: String) {
        val cleaned = secretBase32.trim().uppercase()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val encrypted = encryptWithKeystore(cleaned)
        if (encrypted != null) {
            prefs.putString("paired_secret_b32_enc", encrypted)
            prefs.remove("paired_secret_b32")
        } else {
            prefs.putString("paired_secret_b32", cleaned)
        }
        prefs.apply()
    }

    fun nextParentSequence(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getLong("parent_seq", 0L) + 1L
        prefs.edit().putLong("parent_seq", next).apply()
        return next
    }

    fun getLastAcceptedChildSequence(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("child_last_seq", 0L)
    }

    fun setLastAcceptedChildSequence(context: Context, seq: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("child_last_seq", seq).apply()
    }

    /** Tells a repeated command from one that was overtaken by a newer one and never applied. */
    fun wasApplied(context: Context, sequence: Long): Boolean = sequence in appliedSequences(context)

    fun rememberApplied(context: Context, sequence: Long) {
        val recent = (appliedSequences(context) + sequence).takeLast(100)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("child_applied_seqs", recent.joinToString(",")).apply()
    }

    fun forgetApplied(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("child_applied_seqs").apply()
    }

    private fun appliedSequences(context: Context): List<Long> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("child_applied_seqs", "").orEmpty()
            .split(',').mapNotNull { it.toLongOrNull() }

    fun getLastAcceptedRequestSequence(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("req_last_seq", 0L)
    }

    fun setLastAcceptedRequestSequence(context: Context, seq: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("req_last_seq", seq).apply()
    }

    fun isPairOfferConsumed(context: Context, offerKey: String): Boolean {
        val set = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet("consumed_pair_offers", emptySet()) ?: emptySet()
        return offerKey in set
    }

    fun markPairOfferConsumed(context: Context, offerKey: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = (prefs.getStringSet("consumed_pair_offers", emptySet()) ?: emptySet()).toMutableSet()
        if (next.size > 32) next.clear()
        next.add(offerKey)
        prefs.edit().putStringSet("consumed_pair_offers", next).apply()
    }

    fun getPeerCertFingerprint(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("peer_cert_sha256", null)
    }

    fun setPeerCertFingerprint(context: Context, sha256Hex: String?) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (sha256Hex.isNullOrBlank()) edit.remove("peer_cert_sha256")
        else edit.putString("peer_cert_sha256", sha256Hex.trim().lowercase())
        edit.apply()
    }

    fun setPeerSecretBase32(context: Context, peerId: String, secretBase32: String?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (secretBase32.isNullOrBlank()) {
            prefs.edit().remove("peer_secret_$peerId").apply()
        } else {
            prefs.edit().putString("peer_secret_$peerId", secretBase32.trim().uppercase()).apply()
        }
    }

    fun getPeerSecretBase32(context: Context, peerId: String): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString("peer_secret_$peerId", null) ?: getPairedSecretBase32(context)
    }

    fun nextParentSequenceForPeer(context: Context, peerId: String): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "peer_seq_$peerId"
        val next = maxOf(prefs.getLong(key, 0L), prefs.getLong("parent_seq", 0L)) + 1L
        prefs.edit().putLong(key, next).putLong("parent_seq", next).apply()
        return next
    }

    fun removePeerSecrets(context: Context, peerId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("peer_secret_$peerId")
            .remove("peer_seq_$peerId")
            .apply()
    }

    /** A lasting setting may wait a day for the other phone. A pass or a lock is about right now. */
    private fun defaultLifetimeMs(type: ParentCommandType): Long = when (type) {
        ParentCommandType.SET_BUDGET, ParentCommandType.SET_HOLIDAY_GRACE, ParentCommandType.SET_ROLE_CHILD ->
            24 * 60 * 60_000L
        else -> 10 * 60_000L
    }

    fun signCommand(
        secretBytes: ByteArray,
        type: ParentCommandType,
        ruleId: String,
        valueMinutes: Int,
        sequence: Long,
        issuedAtUtc: Long,
        ttlMs: Long = defaultLifetimeMs(type)
    ): SignedParentCommand {
        val safeRuleId = sanitizeRuleId(ruleId)
        val maxMin = if (type == ParentCommandType.START_GUEST_VISIT) 43_200 else 1440
        val safeMinutes = valueMinutes.coerceIn(0, maxMin)
        val expiresAtUtc = issuedAtUtc + ttlMs
        val payload = "${type.name}|$safeRuleId|$safeMinutes|$sequence|$issuedAtUtc|$expiresAtUtc"
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedParentCommand(type, safeRuleId, safeMinutes, sequence, issuedAtUtc, expiresAtUtc, sig)
    }

    fun verifyToken(
        secretBytes: ByteArray,
        token: String,
        nowUtcMs: Long,
        lastAcceptedSequence: Long
    ): CommandVerifyResult {
        val parts = token.trim().split("|")
        if (parts.size != 8 || parts[0] != "OMNI1") {
            return CommandVerifyResult.Rejected("INVALID_TOKEN_FORMAT")
        }
        val type = runCatching { ParentCommandType.valueOf(parts[1]) }.getOrNull()
            ?: return CommandVerifyResult.Rejected("UNKNOWN_COMMAND_TYPE")
        val ruleId = parts[2]
        if (!RULE_ID_REGEX.matches(ruleId)) {
            return CommandVerifyResult.Rejected("INVALID_RULE_ID")
        }
        val valueMinutes = parts[3].toIntOrNull() ?: return CommandVerifyResult.Rejected("INVALID_VALUE")
        val maxMin = if (type == ParentCommandType.START_GUEST_VISIT) 43_200 else 1440
        if (valueMinutes !in 0..maxMin) {
            return CommandVerifyResult.Rejected("VALUE_OUT_OF_RANGE")
        }
        val seq = parts[4].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_SEQUENCE")
        val issued = parts[5].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_TIMESTAMP")
        val expires = parts[6].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_EXPIRY")
        val sigHex = parts[7]

        if (issued > nowUtcMs + MAX_FUTURE_SKEW_MS) {
            return CommandVerifyResult.Rejected("FUTURE_ISSUED_REJECTED")
        }
        if (expires < issued) {
            return CommandVerifyResult.Rejected("INVALID_EXPIRY_WINDOW")
        }

        val payload = "${type.name}|$ruleId|$valueMinutes|$seq|$issued|$expires"
        val expectedSig = hmacSha256Hex(secretBytes, payload)
        if (!MessageDigest.isEqual(expectedSig.toByteArray(), sigHex.toByteArray())) {
            return CommandVerifyResult.Rejected("INVALID_SIGNATURE")
        }
        if (nowUtcMs > expires) {
            return CommandVerifyResult.Rejected("TOKEN_EXPIRED")
        }
        if (seq <= lastAcceptedSequence) {
            return CommandVerifyResult.Rejected("REPLAY_REJECTED")
        }
        return CommandVerifyResult.Valid(
            SignedParentCommand(type, ruleId, valueMinutes, seq, issued, expires, sigHex)
        )
    }

    fun buildSignedRequest(
        context: Context,
        minutes: Int,
        reason: String,
        nowUtcMs: Long
    ): String? {
        val secretB32 = getPairedSecretBase32(context) ?: return null
        val secretBytes = TotpEngine.decodeBase32(secretB32)
        if (secretBytes.isEmpty()) return null
        val seq = nextParentSequence(context)
        return signChildRequest(secretBytes, getPairId(context), minutes, reason, seq, nowUtcMs).toTokenString()
    }

    fun signProtectionGap(secretBytes: ByteArray, pairId: String, gap: ProtectionGap): String {
        val fields = "${sanitizeRuleId(pairId)}|${gap.fromUtc}|${gap.toUtc}"
        return "$GAP_PREFIX$fields|${hmacSha256Hex(secretBytes, "GAP|$fields")}"
    }

    fun verifyProtectionGap(secretBytes: ByteArray, token: String): ProtectionGap? {
        val fields = token.trim().removePrefix(GAP_PREFIX).substringBeforeLast('|')
        val expected = hmacSha256Hex(secretBytes, "GAP|$fields")
        if (!MessageDigest.isEqual(expected.toByteArray(), token.trim().substringAfterLast('|').toByteArray())) return null
        val (_, from, to) = fields.split('|').takeIf { it.size == 3 } ?: return null
        return ProtectionGap(from.toLongOrNull() ?: return null, to.toLongOrNull() ?: return null)
    }

    /** False when this gap, or a later one, was reported before. */
    fun acceptProtectionGap(context: Context, gap: ProtectionGap): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (gap.toUtc <= prefs.getLong("last_gap_utc", 0L)) return false
        prefs.edit().putLong("last_gap_utc", gap.toUtc).apply()
        return true
    }

    const val GAP_PREFIX = "OMNI_GAP1|"

    fun signChildRequest(
        secretBytes: ByteArray,
        pairId: String,
        minutes: Int,
        reason: String,
        sequence: Long,
        issuedAtUtc: Long
    ): SignedChildRequest {
        val safePair = sanitizeRuleId(pairId)
        val safeMinutes = minutes.coerceIn(1, 240)
        val safeReason = reason.replace("|", " ").trim().take(48).ifEmpty { "Extra time" }
        val payload = "REQ|$safePair|$safeMinutes|$safeReason|$sequence|$issuedAtUtc"
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedChildRequest(safePair, safeMinutes, safeReason, sequence, issuedAtUtc, sig)
    }

    fun verifyChildRequest(
        secretBytes: ByteArray,
        token: String,
        nowUtcMs: Long
    ): SignedChildRequest? {
        val parts = token.trim().split("|")
        if (parts.size != 7 || parts[0] != "OMNI_REQ1") return null
        val pairId = parts[1]
        val minutes = parts[2].toIntOrNull()?.takeIf { it in 1..240 } ?: return null
        val reason = parts[3]
        val seq = parts[4].toLongOrNull() ?: return null
        val issued = parts[5].toLongOrNull() ?: return null
        val sigHex = parts[6]
        if (issued > nowUtcMs + MAX_FUTURE_SKEW_MS || nowUtcMs - issued > 24 * 3_600_000L) return null
        val payload = "REQ|$pairId|$minutes|$reason|$seq|$issued"
        val expected = hmacSha256Hex(secretBytes, payload)
        if (!MessageDigest.isEqual(expected.toByteArray(), sigHex.toByteArray())) return null
        return SignedChildRequest(pairId, minutes, reason, seq, issued, sigHex)
    }

    fun signChildStatus(
        secretBytes: ByteArray,
        pairId: String,
        usedMinutes: Int,
        budgetMinutes: Int,
        isLocked: Boolean,
        issuedAtUtc: Long
    ): SignedChildStatus {
        val safePair = sanitizeRuleId(pairId)
        val payload = "STAT|$safePair|$usedMinutes|$budgetMinutes|${if (isLocked) 1 else 0}|$issuedAtUtc"
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedChildStatus(safePair, usedMinutes, budgetMinutes, isLocked, issuedAtUtc, sig)
    }

    fun verifyChildStatus(
        secretBytes: ByteArray,
        token: String,
        nowUtcMs: Long
    ): SignedChildStatus? {
        val parts = token.trim().split("|")
        if (parts.size != 7 || parts[0] != "OMNI_STAT1") return null
        val pairId = parts[1]
        val used = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val budget = parts[3].toIntOrNull()?.takeIf { it in 0..1440 } ?: return null
        val locked = parts[4] == "1"
        val issued = parts[5].toLongOrNull() ?: return null
        val sigHex = parts[6]
        if (issued > nowUtcMs + MAX_FUTURE_SKEW_MS) return null
        val payload = "STAT|$pairId|$used|$budget|${if (locked) 1 else 0}|$issued"
        val expected = hmacSha256Hex(secretBytes, payload)
        if (!MessageDigest.isEqual(expected.toByteArray(), sigHex.toByteArray())) return null
        return SignedChildStatus(pairId, used, budget, locked, issued, sigHex)
    }

    fun signRestrictedApps(
        secretBytes: ByteArray,
        pairId: String,
        appLabels: List<String>,
        issuedAtUtc: Long
    ): SignedRestrictedApps {
        val safePair = sanitizeRuleId(pairId)
        val csv = appLabels
            .map { it.replace("|", " ").replace(",", " ").trim().take(28) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(25)
            .joinToString(",")
            .ifEmpty { "None" }
        val payload = "APPS|$safePair|$csv|$issuedAtUtc"
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedRestrictedApps(safePair, csv, issuedAtUtc, sig)
    }

    fun verifyRestrictedApps(
        secretBytes: ByteArray,
        token: String,
        nowUtcMs: Long
    ): SignedRestrictedApps? {
        val parts = token.trim().split("|")
        if (parts.size != 5 || parts[0] != "OMNI_APPS1") return null
        val pairId = parts[1]
        val csv = parts[2]
        val issued = parts[3].toLongOrNull() ?: return null
        val sigHex = parts[4]
        if (issued > nowUtcMs + MAX_FUTURE_SKEW_MS) return null
        val payload = "APPS|$pairId|$csv|$issued"
        val expected = hmacSha256Hex(secretBytes, payload)
        if (!MessageDigest.isEqual(expected.toByteArray(), sigHex.toByteArray())) return null
        return SignedRestrictedApps(pairId, csv, issued, sigHex)
    }

    fun saveLastChildStatus(context: Context, status: SignedChildStatus) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("last_stat_used", status.usedMinutes)
            .putInt("last_stat_budget", status.budgetMinutes)
            .putBoolean("last_stat_locked", status.isLocked)
            .putLong("last_stat_utc", status.issuedAtUtc)
            .apply()
    }

    fun getLastChildStatusUtc(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_stat_utc", 0L)

    fun getLastRestrictedAppsUtc(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_apps_utc", 0L)

    fun saveLastRestrictedAppsUtc(context: Context, issuedAtUtc: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("last_apps_utc", issuedAtUtc)
            .apply()
    }

    fun getPairedSecretForPeer(context: Context, peerId: String): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val perPeer = if (peerId.isNotBlank()) prefs.getString("peer_secret_$peerId", null)?.takeIf { it.isNotBlank() } else null
        return perPeer ?: getPairedSecretBase32(context)
    }

    fun getLastChildStatusSummary(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ts = prefs.getLong("last_stat_utc", 0L)
        if (ts <= 0L) return null
        val used = prefs.getInt("last_stat_used", 0)
        val budget = prefs.getInt("last_stat_budget", 60)
        val locked = prefs.getBoolean("last_stat_locked", false)
        return "${used}m / ${budget}m used • ${if (locked) "Resting" else "Active"}"
    }

    fun getLastChildStatusAgeMinutes(context: Context, nowUtcMs: Long): Long? {
        val ts = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_stat_utc", 0L)
        if (ts <= 0L) return null
        return ((nowUtcMs - ts) / 60_000L).coerceAtLeast(0L)
    }

    fun saveLastRestrictedApps(context: Context, appsCsv: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("last_restricted_apps_csv", appsCsv)
            .apply()
    }

    fun getLastRestrictedApps(context: Context): List<String> {
        val csv = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("last_restricted_apps_csv", null) ?: return emptyList()
        if (csv == "None" || csv.isBlank()) return emptyList()
        return csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun savePendingChildRequest(context: Context, req: SignedChildRequest) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("pending_req_pair_id", req.pairId)
            .putInt("pending_req_minutes", req.requestedMinutes)
            .putString("pending_req_reason", req.reason)
            .putLong("pending_req_seq", req.sequence)
            .putLong("pending_req_issued", req.issuedAtUtc)
            .putString("pending_req_sig", req.signatureHex)
            .apply()
    }

    fun getPendingChildRequest(context: Context): SignedChildRequest? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val mins = prefs.getInt("pending_req_minutes", 0)
        if (mins <= 0) return null
        val issued = prefs.getLong("pending_req_issued", 0L)
        if (System.currentTimeMillis() - issued > 2 * 3_600_000L) {
            clearPendingChildRequest(context)
            return null
        }
        return SignedChildRequest(
            pairId = prefs.getString("pending_req_pair_id", "") ?: "",
            requestedMinutes = mins,
            reason = prefs.getString("pending_req_reason", "Extra time") ?: "Extra time",
            sequence = prefs.getLong("pending_req_seq", 0L),
            issuedAtUtc = issued,
            signatureHex = prefs.getString("pending_req_sig", "") ?: ""
        )
    }

    fun clearPendingChildRequest(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("pending_req_pair_id")
            .remove("pending_req_minutes")
            .remove("pending_req_reason")
            .remove("pending_req_seq")
            .remove("pending_req_issued")
            .remove("pending_req_sig")
            .apply()
    }

    fun grantExtraTimeFromPrimary(context: Context, minutes: Int): String? {
        val b32 = getPairedSecretBase32(context) ?: return null
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return null
        val tok = signCommand(
            secretBytes = secretBytes,
            type = ParentCommandType.GRANT_PASS,
            ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
            valueMinutes = minutes.coerceIn(1, 240),
            sequence = nextParentSequence(context),
            issuedAtUtc = TrustedTimeClock.now().trustedUtcMs
        ).toTokenString()
        FamilyOutbox.send(context, tok)
        clearPendingChildRequest(context)
        return tok
    }

    data class LocalPinCheckResult(
        val authorized: Boolean,
        val message: String,
        val lockoutUntilUtc: Long = 0L
    )

    fun setLocalParentPin(context: Context, pin: String): Boolean {
        val cleaned = pin.trim()
        if (cleaned.length < 4 || !cleaned.all { it.isDigit() }) return false
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val hashHex = sha256Hex("$saltHex:$cleaned")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("local_parent_pin_hash", "$saltHex:$hashHex")
            .putInt("local_pin_fails", 0)
            .putLong("local_pin_lockout_until", 0L)
            .apply()
        return true
    }

    fun hasLocalParentPin(context: Context): Boolean {
        return !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("local_parent_pin_hash", null).isNullOrBlank()
    }

    fun verifyLocalParentPinWithGuard(
        context: Context,
        candidate: String,
        nowUtcMs: Long = TrustedTimeClock.now(context = context).trustedUtcMs,
        nowElapsedMs: Long = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L),
        countFailure: Boolean = true
    ): LocalPinCheckResult {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lockoutUntil = prefs.getLong("local_pin_lockout_until", 0L)
        val lockoutUntilElapsed = prefs.getLong("local_pin_lockout_until_elapsed", 0L)
        val savedBoot = prefs.getInt("local_pin_lockout_boot", -1)
        val currentBoot = runCatching {
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0)
        }.getOrDefault(0)
        val wallRemMs = (lockoutUntil - nowUtcMs).coerceAtLeast(0L)
        val elapsedRemMs = if (savedBoot == currentBoot && nowElapsedMs > 0L && lockoutUntilElapsed > 0L) {
            (lockoutUntilElapsed - nowElapsedMs).coerceAtLeast(0L)
        } else 0L
        val remMs = maxOf(wallRemMs, elapsedRemMs)
        if (remMs > 0L) {
            val waitSec = (remMs / 1000L).coerceAtLeast(1L)
            return LocalPinCheckResult(false, "Locked for ${waitSec}s after failed PIN attempts", maxOf(lockoutUntil, nowUtcMs + remMs))
        }
        val stored = prefs.getString("local_parent_pin_hash", null)
            ?: return LocalPinCheckResult(false, "No Quick PIN configured")
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) return LocalPinCheckResult(false, "Invalid stored PIN format")
        val expected = parts[1]
        val actual = sha256Hex("${parts[0]}:${candidate.trim()}")
        if (MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))) {
            prefs.edit()
                .putInt("local_pin_fails", 0)
                .putLong("local_pin_lockout_until", 0L)
                .putLong("local_pin_lockout_until_elapsed", 0L)
                .commit()
            return LocalPinCheckResult(true, "Quick PIN accepted")
        }
        if (!countFailure) return LocalPinCheckResult(false, "Invalid Quick PIN")
        val fails = prefs.getInt("local_pin_fails", 0) + 1
        val cooldownMs = when {
            fails >= 15 -> 2L * 3_600_000L
            fails >= 10 -> 30L * 60_000L
            fails >= 5 -> 5L * 60_000L
            else -> 0L
        }
        val nextLockUntil = if (cooldownMs > 0L) nowUtcMs + cooldownMs else 0L
        val nextLockUntilElapsed = if (cooldownMs > 0L && nowElapsedMs > 0L) nowElapsedMs + cooldownMs else 0L
        prefs.edit()
            .putInt("local_pin_fails", fails)
            .putLong("local_pin_lockout_until", nextLockUntil)
            .putLong("local_pin_lockout_until_elapsed", nextLockUntilElapsed)
            .putInt("local_pin_lockout_boot", currentBoot)
            .commit()
        val msg = if (cooldownMs > 0L) {
            "Invalid Quick PIN ($fails fails) — locked for ${cooldownMs / 60_000L}m"
        } else {
            "Invalid Quick PIN (attempt $fails/5)"
        }
        return LocalPinCheckResult(false, msg, nextLockUntil)
    }

    /** Any accepted code proves the owner is here, so earlier wrong PINs no longer matter. */
    fun resetLocalPinFailures(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("local_pin_fails", 0)
            .putLong("local_pin_lockout_until", 0L)
            .putLong("local_pin_lockout_until_elapsed", 0L)
            .apply()
    }

    fun verifyLocalParentPin(context: Context, candidate: String): Boolean {
        return verifyLocalParentPinWithGuard(context, candidate).authorized
    }

    fun clearLocalParentPin(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("local_parent_pin_hash")
            .putInt("local_pin_fails", 0)
            .putLong("local_pin_lockout_until", 0L)
            .apply()
    }

    /**
     * ECDSA P-256 asymmetric command signing/verification so a paired child device
     * only needs the Primary Phone's public key to verify commands.
     */
    fun signEcdsaPayload(privateKey: java.security.PrivateKey, payload: String): String {
        val sig = java.security.Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(payload.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(sig.sign())
    }

    fun verifyEcdsaPayload(publicKey: java.security.PublicKey, payload: String, sigBase64: String): Boolean {
        return runCatching {
            val sig = java.security.Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(payload.toByteArray(Charsets.UTF_8))
            sig.verify(java.util.Base64.getDecoder().decode(sigBase64))
        }.getOrDefault(false)
    }

    private fun sha256Hex(input: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun getOrCreateKeystoreKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        }
    }.getOrNull()

    private fun encryptWithKeystore(plain: String): String? = runCatching {
        val key = getOrCreateKeystoreKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
        "$ivB64:$ctB64"
    }.getOrNull()

    private fun decryptFromKeystore(packed: String): String? = runCatching {
        val (ivB64, ctB64) = packed.split(":", limit = 2)
        val key = getOrCreateKeystoreKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    private fun hmacSha256Hex(secret: ByteArray, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

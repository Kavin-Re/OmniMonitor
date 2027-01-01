package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import javax.crypto.Mac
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
    val signatureHex: String,
    /** The tag of the one phone this is for, [ALL_PHONES], or null in the first version, which has no target. */
    val targetTag: String? = null
) {
    fun toTokenString(): String {
        val fields = "${type.name}|$ruleId|$valueMinutes|$sequence|$issuedAtUtc|$expiresAtUtc"
        return if (targetTag == null) "OMNI1|$fields|$signatureHex" else "OMNI2|$fields|$targetTag|$signatureHex"
    }

    companion object {
        const val ALL_PHONES = "*"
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

/** What the child's phone shows right now. [code] and [untilUtc] name the reason, see [GuardStatusCode]. */
data class SignedChildStatus2(
    val senderId: String,
    val usedMinutes: Int,
    val allowedMinutes: Int,
    val code: String,
    val untilUtc: Long,
    val issuedAtUtc: Long,
    val signatureHex: String
) {
    fun toTokenString(): String = "OMNI_STAT2|$senderId|$usedMinutes|$allowedMinutes|$code|$untilUtc|$issuedAtUtc|$signatureHex"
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
    private const val WINDOW = 64L
    private const val REQUEST_LIFETIME_MS = 24 * 3_600_000L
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

    /** Tells this phone apart from other children of the same pairing. Random, so it says nothing about the phone. */
    @Synchronized
    fun getDeviceTag(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString("device_tag", null) ?: java.util.UUID.randomUUID().toString().take(8)
            .also { prefs.edit().putString("device_tag", it).apply() }
    }

    fun setPairId(context: Context, pairId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("pair_id", sanitizeRuleId(pairId)).apply()
    }

    fun getPairedSecretBase32(context: Context): String? = readSecret(context, "paired_secret_b32")

    fun setPairedSecretBase32(context: Context, secretBase32: String) = storeSecret(context, "paired_secret_b32", secretBase32)

    /** Secrets written before they were wrapped are plain text. The first read wraps them. */
    private fun readSecret(context: Context, key: String): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString("${key}_enc", null)?.let(::unwrap)?.let { return it }
        val plain = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return null
        storeSecret(context, key, plain)
        return plain
    }

    /** Falls back to plain text on phones whose Keystore does not work, so that pairing still works there. */
    private fun storeSecret(context: Context, key: String, secretBase32: String) {
        val cleaned = secretBase32.trim().uppercase()
        val wrapped = wrap(cleaned)
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (wrapped != null) {
            edit.putString("${key}_enc", wrapped).remove(key)
        } else {
            edit.putString(key, cleaned).remove("${key}_enc")
        }
        edit.apply()
    }

    private fun wrap(plain: String): String? = runCatching {
        val (encrypted, iv) = TotpEngine.wrapSecretWithKeystore(plain.toByteArray(Charsets.UTF_8), KEY_ALIAS)
        "$iv:$encrypted"
    }.getOrNull()

    private fun unwrap(packed: String): String? = runCatching {
        val (iv, encrypted) = packed.split(":", limit = 2)
        String(TotpEngine.unwrapSecretWithKeystore(encrypted, iv, KEY_ALIAS), Charsets.UTF_8)
    }.getOrNull()

    fun nextParentSequence(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getLong("parent_seq", 0L) + 1L
        prefs.edit().putLong("parent_seq", next).apply()
        return next
    }

    /** Each number of a command counts once, also when a newer one arrived first. Restarts do not forget it. */
    fun isNewSequence(context: Context, sequence: Long): Boolean {
        val highest = getLastAcceptedChildSequence(context)
        return when {
            sequence > highest -> true
            highest - sequence >= WINDOW -> false
            else -> acceptedWindow(context, highest) ushr (highest - sequence).toInt() and 1L == 0L
        }
    }

    fun acceptSequence(context: Context, sequence: Long) {
        val highest = getLastAcceptedChildSequence(context)
        val window = acceptedWindow(context, highest)
        val next = if (sequence > highest) {
            val step = sequence - highest
            (if (step >= WINDOW) 0L else window shl step.toInt()) or 1L
        } else {
            window or (1L shl (highest - sequence).toInt())
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("child_last_seq", maxOf(highest, sequence)).putLong("child_seq_window", next).commit()
    }

    /** Bit 0 is the highest number. After an update from a version without it, every earlier number counts as used. */
    private fun acceptedWindow(context: Context, highest: Long): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("child_seq_window", if (highest > 0L) -1L else 0L)

    /** The newest command of each kind that reached this phone, so that a late one does not undo it. */
    fun newestSequence(context: Context, type: ParentCommandType, ruleId: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("newest_${type.name}_$ruleId", 0L)

    fun rememberNewest(context: Context, cmd: SignedParentCommand) {
        if (cmd.sequence <= newestSequence(context, cmd.type, cmd.ruleId)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("newest_${cmd.type.name}_${cmd.ruleId}", cmd.sequence).commit()
    }

    /** True when the parent gave a newer command that decides about the same thing. Applying this one would undo it. */
    fun isSuperseded(context: Context, cmd: SignedParentCommand): Boolean {
        val decidedBy = when (cmd.type) {
            ParentCommandType.SET_BUDGET, ParentCommandType.SET_HOLIDAY_GRACE -> listOf(cmd.type)
            ParentCommandType.LOCK_NOW -> listOf(
                ParentCommandType.LOCK_NOW, ParentCommandType.UNLOCK_ALL, ParentCommandType.SET_BUDGET, ParentCommandType.GRANT_PASS
            )
            ParentCommandType.UNLOCK_ALL -> listOf(ParentCommandType.LOCK_NOW, ParentCommandType.UNLOCK_ALL, ParentCommandType.SET_BUDGET)
            ParentCommandType.GRANT_PASS -> listOf(ParentCommandType.LOCK_NOW)
            ParentCommandType.START_GUEST_VISIT, ParentCommandType.END_GUEST_VISIT ->
                listOf(ParentCommandType.START_GUEST_VISIT, ParentCommandType.END_GUEST_VISIT)
            else -> emptyList()
        }
        return decidedBy.any { newestSequence(context, it, cmd.ruleId) > cmd.sequence }
    }

    fun isInWindow(context: Context, sequence: Long): Boolean = getLastAcceptedChildSequence(context) - sequence < WINDOW

    /** True once the parent's app has shown that it reads the second version of reports. */
    fun isParentCurrent(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("parent_is_current", false)

    fun setParentCurrent(context: Context) {
        if (!isParentCurrent(context)) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("parent_is_current", true).apply()
        }
    }

    /** A new pairing counts its commands from the start. */
    fun startNewPairing(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit().putLong("child_last_seq", 0L).remove("child_seq_window").remove("child_applied_seqs").remove("parent_is_current")
        prefs.all.keys.filter { it.startsWith("newest_") }.forEach(edit::remove)
        edit.commit()
    }

    fun getLastAcceptedChildSequence(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("child_last_seq", 0L)
    }

    /** Tells a repeated command from one that this phone refused. */
    fun wasApplied(context: Context, sequence: Long): Boolean = sequence in appliedSequences(context)

    fun rememberApplied(context: Context, sequence: Long) {
        val recent = (appliedSequences(context) + sequence).takeLast(100)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("child_applied_seqs", recent.joinToString(",")).apply()
    }

    private fun appliedSequences(context: Context): List<Long> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("child_applied_seqs", "").orEmpty()
            .split(',').mapNotNull { it.toLongOrNull() }

    /**
     * False when this very request was accepted before. Several children share one pairing, and each counts
     * its own sequence, so a lower number does not mean a repeat. A request is valid for a day, as is this list.
     */
    fun acceptChildRequest(context: Context, req: SignedChildRequest, nowUtcMs: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val accepted = prefs.getStringSet("accepted_requests", emptySet()).orEmpty()
            .filter { nowUtcMs - (it.substringBefore(':').toLongOrNull() ?: 0L) <= REQUEST_LIFETIME_MS }
        val entry = "${req.issuedAtUtc}:${req.signatureHex}"
        if (entry in accepted) return false
        prefs.edit().putStringSet("accepted_requests", (accepted + entry).toSet()).apply()
        return true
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
        if (secretBase32.isNullOrBlank()) removePeerSecret(context, peerId)
        else storeSecret(context, "peer_secret_$peerId", secretBase32)
    }

    fun getPeerSecretBase32(context: Context, peerId: String): String? =
        readSecret(context, "peer_secret_$peerId") ?: getPairedSecretBase32(context)

    private fun removePeerSecret(context: Context, peerId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("peer_secret_$peerId")
            .remove("peer_secret_${peerId}_enc")
            .apply()
    }

    fun nextParentSequenceForPeer(context: Context, peerId: String): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "peer_seq_$peerId"
        val next = maxOf(prefs.getLong(key, 0L), prefs.getLong("parent_seq", 0L)) + 1L
        prefs.edit().putLong(key, next).putLong("parent_seq", next).apply()
        return next
    }

    fun removePeerSecrets(context: Context, peerId: String) {
        removePeerSecret(context, peerId)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("peer_seq_$peerId").apply()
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
        ttlMs: Long = defaultLifetimeMs(type),
        targetTag: String? = null
    ): SignedParentCommand {
        val safeRuleId = sanitizeRuleId(ruleId)
        val maxMin = if (type == ParentCommandType.START_GUEST_VISIT) 43_200 else 1440
        val safeMinutes = valueMinutes.coerceIn(0, maxMin)
        val expiresAtUtc = issuedAtUtc + ttlMs
        val payload = commandPayload("${type.name}|$safeRuleId|$safeMinutes|$sequence|$issuedAtUtc|$expiresAtUtc", targetTag)
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedParentCommand(type, safeRuleId, safeMinutes, sequence, issuedAtUtc, expiresAtUtc, sig, targetTag)
    }

    private fun commandPayload(fields: String, targetTag: String?) = if (targetTag == null) fields else "OMNI2|$fields|$targetTag"

    fun isCommand(token: String): Boolean = token.startsWith("OMNI1|") || token.startsWith("OMNI2|")

    /** For a command that names another phone. It is not an answer to the parent, so nothing is sent back. */
    const val OTHER_PHONE = "FOR_ANOTHER_PHONE"

    /** [lastAcceptedSequence] may be [Long.MIN_VALUE] when the caller checks the number with [isNewSequence]. */
    fun verifyToken(
        secretBytes: ByteArray,
        token: String,
        nowUtcMs: Long,
        lastAcceptedSequence: Long,
        ownTag: String = ""
    ): CommandVerifyResult {
        val all = token.trim().split("|")
        val hasTarget = all.size == 9 && all[0] == "OMNI2"
        if (!hasTarget && (all.size != 8 || all[0] != "OMNI1")) {
            return CommandVerifyResult.Rejected("INVALID_TOKEN_FORMAT")
        }
        val targetTag = if (hasTarget) all[7] else null
        val parts = if (hasTarget) all.take(7) + all[8] else all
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

        val payload = commandPayload("${type.name}|$ruleId|$valueMinutes|$seq|$issued|$expires", targetTag)
        val expectedSig = hmacSha256Hex(secretBytes, payload)
        if (!MessageDigest.isEqual(expectedSig.toByteArray(), sigHex.toByteArray())) {
            return CommandVerifyResult.Rejected("INVALID_SIGNATURE")
        }
        if (targetTag != null && targetTag != SignedParentCommand.ALL_PHONES && targetTag != ownTag) {
            return CommandVerifyResult.Rejected(OTHER_PHONE)
        }
        if (nowUtcMs > expires) {
            return CommandVerifyResult.Rejected("TOKEN_EXPIRED")
        }
        if (seq <= lastAcceptedSequence) {
            return CommandVerifyResult.Rejected("REPLAY_REJECTED")
        }
        return CommandVerifyResult.Valid(
            SignedParentCommand(type, ruleId, valueMinutes, seq, issued, expires, sigHex, targetTag)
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
        return signChildRequest(secretBytes, ChildPhone.ownSenderId(context), minutes, reason, seq, nowUtcMs).toTokenString()
    }

    fun signProtectionGap(secretBytes: ByteArray, pairId: String, gap: ProtectionGap): String {
        val fields = "${sanitizeRuleId(pairId)}|${gap.fromUtc}|${gap.toUtc}" + if (gap.webFilterOnly) "|$GAP_WEB_FILTER" else ""
        return "$GAP_PREFIX$fields|${hmacSha256Hex(secretBytes, "GAP|$fields")}"
    }

    fun verifyProtectionGap(secretBytes: ByteArray, token: String): ProtectionGap? {
        val fields = token.trim().removePrefix(GAP_PREFIX).substringBeforeLast('|')
        val expected = hmacSha256Hex(secretBytes, "GAP|$fields")
        if (!MessageDigest.isEqual(expected.toByteArray(), token.trim().substringAfterLast('|').toByteArray())) return null
        val parts = fields.split('|')
        val webFilterOnly = parts.size == 4 && parts[3] == GAP_WEB_FILTER
        if (parts.size != 3 && !webFilterOnly) return null
        return ProtectionGap(parts[1].toLongOrNull() ?: return null, parts[2].toLongOrNull() ?: return null, webFilterOnly)
    }

    /** False when this gap, or a later one of the same phone, was reported before. */
    fun acceptProtectionGap(context: Context, gap: ProtectionGap, tag: String = ""): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = if (tag.isEmpty()) "last_gap_utc" else "last_gap_utc:$tag"
        if (gap.toUtc <= prefs.getLong(key, 0L)) return false
        prefs.edit().putLong(key, gap.toUtc).apply()
        return true
    }

    const val GAP_PREFIX = "OMNI_GAP1|"
    private const val GAP_WEB_FILTER = "WEB"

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
        if (issued > nowUtcMs + MAX_FUTURE_SKEW_MS || nowUtcMs - issued > REQUEST_LIFETIME_MS) return null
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

    fun signChildStatus2(
        secretBytes: ByteArray, senderId: String, usedMinutes: Int, allowedMinutes: Int, code: String, untilUtc: Long, issuedAtUtc: Long
    ): SignedChildStatus2 {
        val sender = sanitizeRuleId(senderId)
        val sig = hmacSha256Hex(secretBytes, "STAT2|$sender|$usedMinutes|$allowedMinutes|$code|$untilUtc|$issuedAtUtc")
        return SignedChildStatus2(sender, usedMinutes, allowedMinutes, code, untilUtc, issuedAtUtc, sig)
    }

    fun verifyChildStatus2(secretBytes: ByteArray, token: String, nowUtcMs: Long): SignedChildStatus2? {
        val parts = token.trim().split("|")
        if (parts.size != 8 || parts[0] != "OMNI_STAT2") return null
        val used = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val allowed = parts[3].toIntOrNull()?.takeIf { it in 0..2880 } ?: return null
        val until = parts[5].toLongOrNull() ?: return null
        val issued = parts[6].toLongOrNull()?.takeIf { it <= nowUtcMs + MAX_FUTURE_SKEW_MS } ?: return null
        val expected = hmacSha256Hex(secretBytes, "STAT2|${parts.subList(1, 7).joinToString("|")}")
        if (!MessageDigest.isEqual(expected.toByteArray(), parts[7].toByteArray())) return null
        return SignedChildStatus2(parts[1], used, allowed, parts[4], until, issued, parts[7])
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

    fun getPairedSecretForPeer(context: Context, peerId: String): String? =
        if (peerId.isBlank()) getPairedSecretBase32(context) else getPeerSecretBase32(context, ChildPhone.of(peerId).pairId)

    /** One open request for each phone, so that a second child does not replace the first one's. */
    fun savePendingChildRequest(context: Context, req: SignedChildRequest) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PENDING_PREFIX + ChildPhone.of(req.pairId).tag, req.toTokenString()).apply()
    }

    /** Oldest first. */
    fun getPendingChildRequests(context: Context, nowUtcMs: Long = System.currentTimeMillis()): List<SignedChildRequest> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.all.filterKeys { it.startsWith(PENDING_PREFIX) }.mapNotNull { (key, token) ->
            // It was verified before it was saved.
            val p = (token as? String)?.split('|')?.takeIf { it.size == 7 }
            val request = p?.let {
                SignedChildRequest(
                    it[1], it[2].toIntOrNull() ?: return@let null, it[3], it[4].toLongOrNull() ?: return@let null,
                    it[5].toLongOrNull() ?: return@let null, it[6]
                )
            }
            if (request == null || nowUtcMs - request.issuedAtUtc > PENDING_LIFETIME_MS) {
                prefs.edit().remove(key).apply()
                null
            } else request
        }.sortedBy { it.issuedAtUtc }
    }

    fun clearPendingChildRequest(context: Context, tag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PENDING_PREFIX + tag).apply()
    }

    private const val PENDING_PREFIX = "request:"
    private const val PENDING_LIFETIME_MS = 2 * 3_600_000L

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
            .clearPinLockout()
            .apply()
        return true
    }

    private fun SharedPreferences.Editor.clearPinLockout() = this
        .putInt("local_pin_fails", 0)
        .putLong("local_pin_lockout_until", 0L)
        .putLong("local_pin_lockout_until_elapsed", 0L)

    fun hasLocalParentPin(context: Context): Boolean {
        return !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("local_parent_pin_hash", null).isNullOrBlank()
    }

    private const val WRONG_PIN = "That PIN did not match. Try again."

    private fun pinPauseMs(fails: Int): Long = when {
        fails >= 15 -> 2L * 3_600_000L
        fails >= 10 -> 30L * 60_000L
        fails >= 5 -> 5L * 60_000L
        else -> 0L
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
        // After an offline restart the clock may be up to 10 minutes ahead. The pause then has to pass once more since the
        // start, unless it ended so long ago that this cannot be the reason.
        val restartRemMs = if (lockoutUntil > 0L && savedBoot != currentBoot && nowUtcMs - lockoutUntil < 10 * 60_000L &&
            !TrustedTimeClock.now(context = context).isNetworkSynced
        ) {
            (pinPauseMs(prefs.getInt("local_pin_fails", 0)) - nowElapsedMs).coerceAtLeast(0L)
        } else 0L
        val remMs = maxOf(wallRemMs, elapsedRemMs, restartRemMs)
        if (remMs > 0L) {
            return LocalPinCheckResult(false, TotpVerificationService.paused(remMs), maxOf(lockoutUntil, nowUtcMs + remMs))
        }
        val stored = prefs.getString("local_parent_pin_hash", null)
            ?: return LocalPinCheckResult(false, "No Quick PIN configured")
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) return LocalPinCheckResult(false, "Invalid stored PIN format")
        val expected = parts[1]
        val actual = sha256Hex("${parts[0]}:${candidate.trim()}")
        if (MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))) {
            prefs.edit()
                .clearPinLockout()
                .commit()
            return LocalPinCheckResult(true, "Quick PIN accepted")
        }
        if (!countFailure) return LocalPinCheckResult(false, WRONG_PIN)
        val fails = prefs.getInt("local_pin_fails", 0) + 1
        val cooldownMs = pinPauseMs(fails)
        val nextLockUntil = if (cooldownMs > 0L) nowUtcMs + cooldownMs else 0L
        val nextLockUntilElapsed = if (cooldownMs > 0L && nowElapsedMs > 0L) nowElapsedMs + cooldownMs else 0L
        prefs.edit()
            .putInt("local_pin_fails", fails)
            .putLong("local_pin_lockout_until", nextLockUntil)
            .putLong("local_pin_lockout_until_elapsed", nextLockUntilElapsed)
            .putInt("local_pin_lockout_boot", currentBoot)
            .commit()
        val msg = if (cooldownMs > 0L) {
            "That PIN did not match. " + TotpVerificationService.paused(cooldownMs)
        } else {
            WRONG_PIN
        }
        return LocalPinCheckResult(false, msg, nextLockUntil)
    }

    /** Any accepted code proves the owner is here, so earlier wrong PINs no longer matter. */
    fun resetLocalPinFailures(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .clearPinLockout()
            .apply()
    }

    fun verifyLocalParentPin(context: Context, candidate: String): Boolean {
        return verifyLocalParentPinWithGuard(context, candidate).authorized
    }

    fun clearLocalParentPin(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("local_parent_pin_hash")
            .clearPinLockout()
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

    private fun hmacSha256Hex(secret: ByteArray, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

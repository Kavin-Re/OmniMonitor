package com.omnimonitor.app.feature.lockout

import android.content.Context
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
    UNLOCK_ALL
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

sealed interface CommandVerifyResult {
    data class Valid(val command: SignedParentCommand) : CommandVerifyResult
    data class Rejected(val reason: String) : CommandVerifyResult
}

object ParentCommandEngine {
    private const val PREFS = "omnimonitor_parent_child"

    fun getRole(context: Context): DeviceRole {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("role", DeviceRole.STANDALONE.name)
        return runCatching { DeviceRole.valueOf(raw ?: DeviceRole.STANDALONE.name) }.getOrDefault(DeviceRole.STANDALONE)
    }

    fun setRole(context: Context, role: DeviceRole) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("role", role.name).apply()
    }

    fun getPairedSecretBase32(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("paired_secret_b32", null)
    }

    fun setPairedSecretBase32(context: Context, secretBase32: String) {
        val cleaned = secretBase32.trim().uppercase()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("paired_secret_b32", cleaned).apply()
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

    fun signCommand(
        secretBytes: ByteArray,
        type: ParentCommandType,
        ruleId: String,
        valueMinutes: Int,
        sequence: Long,
        issuedAtUtc: Long,
        ttlMs: Long = 10 * 60_000L
    ): SignedParentCommand {
        val expiresAtUtc = issuedAtUtc + ttlMs
        val payload = "${type.name}|$ruleId|$valueMinutes|$sequence|$issuedAtUtc|$expiresAtUtc"
        val sig = hmacSha256Hex(secretBytes, payload)
        return SignedParentCommand(type, ruleId, valueMinutes, sequence, issuedAtUtc, expiresAtUtc, sig)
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
        val valueMinutes = parts[3].toIntOrNull() ?: return CommandVerifyResult.Rejected("INVALID_VALUE")
        val seq = parts[4].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_SEQUENCE")
        val issued = parts[5].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_TIMESTAMP")
        val expires = parts[6].toLongOrNull() ?: return CommandVerifyResult.Rejected("INVALID_EXPIRY")
        val sigHex = parts[7]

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

    private fun hmacSha256Hex(secret: ByteArray, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

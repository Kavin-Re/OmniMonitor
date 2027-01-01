package com.omnimonitor.app.feature.lockout

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class TotpAlgorithm(val hmacName: String, val otpauthName: String) {
    SHA1("HmacSHA1", "SHA1"),
    SHA256("HmacSHA256", "SHA256")
}

sealed interface TotpVerifyResult {
    data class Accepted(val step: Long) : TotpVerifyResult
    data class ClockSkewHint(val deltaSteps: Int) : TotpVerifyResult
    data class ReplayRejected(val step: Long) : TotpVerifyResult
    data class BruteForceLocked(val lockoutUntilUtc: Long) : TotpVerifyResult
    data class Invalid(val failedAttempts: Int, val lockoutUntilUtc: Long) : TotpVerifyResult
}

object TotpEngine {
    const val KEYSTORE_ALIAS = "omnimonitor_totp_aes_v1"
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun generateSecretBytes(numBytes: Int = 20): ByteArray {
        return ByteArray(numBytes).also { SecureRandom().nextBytes(it) }
    }

    fun encodeBase32(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                out.append(BASE32_ALPHABET[(buffer shr (bitsLeft - 5)) and 0x1F])
                bitsLeft -= 5
            }
        }
        if (bitsLeft > 0) {
            out.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return out.toString()
    }

    fun decodeBase32(base32: String): ByteArray {
        val cleaned = base32.uppercase().filter { it in BASE32_ALPHABET }
        val out = ArrayList<Byte>((cleaned.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        for (c in cleaned) {
            val value = BASE32_ALPHABET.indexOf(c)
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.add(((buffer shr (bitsLeft - 8)) and 0xFF).toByte())
                bitsLeft -= 8
            }
        }
        return out.toByteArray()
    }

    fun buildOtpAuthUri(
        account: String,
        issuer: String = "OmniGuard",
        secretBase32: String,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
        digits: Int = 6,
        periodSeconds: Int = 30
    ): String {
        return "otpauth://totp/$issuer:$account?secret=$secretBase32&issuer=$issuer&algorithm=${algorithm.otpauthName}&digits=$digits&period=$periodSeconds"
    }

    /**
     * RFC 6238 / RFC 4226 HOTP/TOTP generator.
     */
    fun generateCodeForStep(
        secret: ByteArray,
        step: Long,
        digits: Int = 6,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1
    ): String {
        val msg = ByteBuffer.allocate(8).putLong(step).array()
        val mac = Mac.getInstance(algorithm.hmacName)
        mac.init(SecretKeySpec(secret, algorithm.hmacName))
        val hash = mac.doFinal(msg)

        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)

        var mod = 1
        repeat(digits) { mod *= 10 }
        val otp = binary % mod
        return otp.toString().padStart(digits, '0')
    }

    fun generateCodeAtTime(
        secret: ByteArray,
        timeSeconds: Long,
        periodSeconds: Int = 30,
        digits: Int = 6,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1
    ): String {
        val step = Math.floorDiv(timeSeconds, periodSeconds.toLong())
        return generateCodeForStep(secret, step, digits, algorithm)
    }

    fun verifyWithGuards(
        secret: ByteArray,
        candidateCode: String,
        nowUtcMs: Long,
        lastAcceptedStep: Long,
        failedAttempts: Int,
        lockoutUntilUtc: Long,
        periodSeconds: Int = 30,
        digits: Int = 6,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1,
        allowClockRollbackReset: Boolean = false
    ): TotpVerifyResult {
        if (nowUtcMs < lockoutUntilUtc) {
            return TotpVerifyResult.BruteForceLocked(lockoutUntilUtc)
        }
        val normalized = candidateCode.trim()
        val currentStep = Math.floorDiv(nowUtcMs / 1000L, periodSeconds.toLong())
        val currentExpected = generateCodeForStep(secret, currentStep, digits, algorithm)

        if (constantTimeEquals(normalized, currentExpected)) {
            val largeFutureRollback = allowClockRollbackReset && (lastAcceptedStep - currentStep > 10L)
            if (currentStep <= lastAcceptedStep && !largeFutureRollback) {
                return TotpVerifyResult.ReplayRejected(currentStep)
            }
            return TotpVerifyResult.Accepted(currentStep)
        }

        // Check ±1 step for clock skew hint
        val prevExpected = generateCodeForStep(secret, currentStep - 1, digits, algorithm)
        if (constantTimeEquals(normalized, prevExpected)) {
            return TotpVerifyResult.ClockSkewHint(-1)
        }
        val nextExpected = generateCodeForStep(secret, currentStep + 1, digits, algorithm)
        if (constantTimeEquals(normalized, nextExpected)) {
            return TotpVerifyResult.ClockSkewHint(1)
        }

        val nextFails = failedAttempts + 1
        val cooldownMs = when {
            nextFails >= 6 -> 1_800_000L // 30 min
            nextFails == 5 -> 600_000L // 10 min
            nextFails == 4 -> 120_000L // 2 min
            nextFails == 3 -> 30_000L  // 30 sec
            else -> 0L
        }
        return TotpVerifyResult.Invalid(
            failedAttempts = nextFails,
            lockoutUntilUtc = if (cooldownMs > 0L) nowUtcMs + cooldownMs else 0L
        )
    }

    /**
     * Generates 80-bit entropy recovery codes and their salted SHA-256 hashes.
     */
    fun generateRecoveryCodes(count: Int = 8, nowUtcMs: Long = System.currentTimeMillis()): Pair<List<String>, List<TotpRecoveryCodeEntity>> {
        val rng = SecureRandom()
        val plainCodes = mutableListOf<String>()
        val entities = mutableListOf<TotpRecoveryCodeEntity>()
        repeat(count) {
            val raw = ByteArray(10) // 80-bit entropy
            rng.nextBytes(raw)
            val code = encodeBase32(raw).chunked(4).joinToString("-")
            val salt = ByteArray(16).also { rng.nextBytes(it) }
            val saltHex = salt.toHex()
            val hashHex = sha256Hex(saltHex + ":" + code.replace("-", "").uppercase())
            plainCodes += code
            entities += TotpRecoveryCodeEntity(
                codeHashHex = hashHex,
                saltHex = saltHex,
                used = false,
                usedAtUtc = null,
                createdAtUtc = nowUtcMs
            )
        }
        return plainCodes to entities
    }

    fun matchesRecoveryCode(candidate: String, entity: TotpRecoveryCodeEntity): Boolean {
        if (entity.used) return false
        val normalized = candidate.filter { it != '-' && !it.isWhitespace() }.uppercase()
        val expectedHash = sha256Hex(entity.saltHex + ":" + normalized)
        return constantTimeEquals(expectedHash, entity.codeHashHex)
    }

    fun wrapSecretWithKeystore(secret: ByteArray, alias: String = KEYSTORE_ALIAS): Pair<String, String> {
        val key = getOrCreateKeystoreAesKey(alias)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(secret)
        return Base64.encodeToString(encrypted, Base64.NO_WRAP) to Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    }

    /** Throws when the phone's Keystore cannot give back what it just took, as on a few phones with a broken one. */
    fun wrapSecretAndReadBack(secret: ByteArray): Pair<String, String> = wrapSecretWithKeystore(secret).also { (encrypted, iv) ->
        check(unwrapSecretWithKeystore(encrypted, iv, KEYSTORE_ALIAS).contentEquals(secret)) { "The Keystore lost the secret" }
    }

    fun unwrapSecretWithKeystore(config: TotpConfigEntity): ByteArray =
        unwrapSecretWithKeystore(config.encryptedSecretBase64, config.ivBase64, config.keystoreAlias)

    fun unwrapSecretWithKeystore(encryptedBase64: String, ivBase64: String, alias: String): ByteArray {
        val key = getOrCreateKeystoreAesKey(alias)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivBase64, Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(encryptedBase64, Base64.NO_WRAP))
    }

    private fun getOrCreateKeystoreAesKey(alias: String): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}

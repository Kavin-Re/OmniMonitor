package com.omnimonitor.sentinel

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

enum class BootTrust { VERIFIED, FAILED, UNKNOWN }

data class KeyAttestationStatus(
    val trust: BootTrust,
    val detail: String,
    val insideSecureHardware: Boolean = false,
    val verifiedBootFromTee: String? = null,
    val deviceLockedFromTee: Boolean? = null,
    /** Certificate numbers of the whole chain, in each way of writing. Empty when it does not lead to Google. */
    val chainSerials: List<String> = emptyList(),
    val revoked: Boolean = false,
    /** True when the key store failed, which may be over at the next try. */
    val noAnswer: Boolean = false
)

/** Asks the phone's security chip for a signed statement about the boot state, and checks who signed it. */
object BootAttestation {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val EXTENSION_OID = "1.3.6.1.4.1.11129.2.1.17"
    private const val ROOT_OF_TRUST_TAG = 704

    fun check(context: Context): KeyAttestationStatus {
        val alias = "omnisentinel_attest_${UUID.randomUUID()}"
        return try {
            val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
                initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setAttestationChallenge(challenge)
                        .build()
                )
            }.generateKeyPair()
            val chain = keyStore().getCertificateChain(alias).orEmpty().map { it as X509Certificate }
            evaluate(chain, challenge, googleRoots(context))
        } catch (e: Exception) {
            KeyAttestationStatus(BootTrust.UNKNOWN, "Could not verify: this phone gave no hardware statement (${e.javaClass.simpleName}).", noAnswer = true)
        } finally {
            runCatching { keyStore().deleteEntry(alias) }
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /** From https://android.googleapis.com/attestation/root. The post-quantum root there signs only post-quantum keys. */
    internal fun googleRoots(context: Context): List<PublicKey> =
        context.resources.openRawResource(R.raw.attestation_roots).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).map { it.publicKey }
        }

    fun evaluate(chain: List<X509Certificate>, challenge: ByteArray, trustedRoots: List<PublicKey>): KeyAttestationStatus {
        val status = judge(chain, challenge, trustedRoots)
        val fromGoogle = chain.size >= 2 && trustedRoots.any { it.encoded.contentEquals(chain.last().publicKey.encoded) }
        return if (fromGoogle) status.copy(chainSerials = chain.flatMap(AttestationStatusList::serials)) else status
    }

    private fun judge(chain: List<X509Certificate>, challenge: ByteArray, trustedRoots: List<PublicKey>): KeyAttestationStatus {
        fun unknown(why: String) = KeyAttestationStatus(BootTrust.UNKNOWN, "Could not verify: $why")
        fun failed(why: String) = KeyAttestationStatus(BootTrust.FAILED, why)

        if (chain.size < 2) return unknown("this phone does not sign its boot state.")
        val signed = chain.indices.all { i ->
            runCatching { chain[i].verify(chain[minOf(i + 1, chain.lastIndex)].publicKey) }.isSuccess
        }
        if (!signed) return failed("The certificate chain is broken, so the boot state may be forged.")
        if (trustedRoots.none { it.encoded.contentEquals(chain.last().publicKey.encoded) }) {
            return unknown("the statement was not signed by Google's root.")
        }
        // Dates are not checked: phones from before 2021 carry expired certificates that Google still trusts.
        // Only the statement nearest to the root is real. One below it may come from an extended, faked chain.
        val statement = chain.last { it.getExtensionValue(EXTENSION_OID) != null || it === chain.first() }
        if (statement !== chain.first()) return failed("The certificate chain was extended, so the boot state may be forged.")
        val description = statement.getExtensionValue(EXTENSION_OID)?.let { parse(it) } ?: return unknown("the statement could not be read.")
        if (!description.challenge.contentEquals(challenge)) return failed("The phone answered with an old or copied statement.")
        val secure = description.securityLevel >= 1
        if (!secure) return unknown("the statement does not come from secure hardware.")
        val state = description.bootState
        val locked = description.locked
        if (state == null || locked == null) return unknown("the secure hardware left out the boot state.").copy(insideSecureHardware = true)
        val label = when (state) {
            0 -> "Verified (Green)"
            1 -> "Self-Signed (Yellow)"
            2 -> "Unverified / Unlocked (Orange)"
            3 -> "Verification Failed (Red)"
            else -> "Code $state"
        }
        val (trust, detail) = when {
            locked && state == 0 -> BootTrust.VERIFIED to "The security chip confirms a locked bootloader and an original system."
            locked && state == 1 -> BootTrust.UNKNOWN to "The bootloader is locked with a custom key. That is normal only if you installed another system yourself."
            else -> BootTrust.FAILED to "The security chip reports ${if (locked) "a failed system check" else "an unlocked bootloader"}."
        }
        return KeyAttestationStatus(trust, detail, insideSecureHardware = true, verifiedBootFromTee = label, deviceLockedFromTee = locked)
    }

    internal class Description(val securityLevel: Int, val challenge: ByteArray, val locked: Boolean?, val bootState: Int?)

    /**
     * KeyDescription ::= SEQUENCE { version, securityLevel, version, securityLevel, challenge, uniqueId, software, hardware }.
     * The boot state counts only in the hardware list, because Android itself writes the software list.
     */
    internal fun parse(extension: ByteArray): Description? {
        val outer = readTlv(extension, 0) ?: return null
        val description = if (outer.tag == 0x04) readTlv(outer.value, 0) ?: return null else outer
        val fields = split(description.value)
        if (description.tag != 0x30 || fields.size < 8) return null
        val rootOfTrust = split(fields[7].value).firstOrNull { it.tagNumber == ROOT_OF_TRUST_TAG }
            ?.let { readTlv(it.value, 0) }?.let { split(it.value) }
        return Description(
            securityLevel = fields[1].value.singleOrNull()?.toInt() ?: return null,
            challenge = fields[4].value,
            locked = rootOfTrust?.getOrNull(1)?.value?.singleOrNull()?.let { it != 0.toByte() },
            bootState = rootOfTrust?.getOrNull(2)?.value?.singleOrNull()?.toInt()
        )
    }

    private class Tlv(val tag: Int, val tagNumber: Int, val value: ByteArray, val nextOffset: Int)

    private fun readTlv(bytes: ByteArray, start: Int): Tlv? {
        if (start >= bytes.size) return null
        var pos = start
        val first = bytes[pos++].toInt() and 0xFF
        var tagNumber = first and 0x1F
        if (tagNumber == 0x1F) {
            tagNumber = 0
            while (pos < bytes.size) {
                val b = bytes[pos++].toInt() and 0xFF
                tagNumber = (tagNumber shl 7) or (b and 0x7F)
                if ((b and 0x80) == 0) break
            }
        }
        if (pos >= bytes.size) return null
        val lengthByte = bytes[pos++].toInt() and 0xFF
        var length = lengthByte
        if ((lengthByte and 0x80) != 0) {
            val count = lengthByte and 0x7F
            if (count == 0 || count > 4 || pos + count > bytes.size) return null
            length = 0
            repeat(count) { length = (length shl 8) or (bytes[pos++].toInt() and 0xFF) }
        }
        if (length < 0 || length > bytes.size - pos) return null
        return Tlv(first, tagNumber, bytes.copyOfRange(pos, pos + length), pos + length)
    }

    private fun split(bytes: ByteArray): List<Tlv> = generateSequence(readTlv(bytes, 0)) { readTlv(bytes, it.nextOffset) }.toList()
}

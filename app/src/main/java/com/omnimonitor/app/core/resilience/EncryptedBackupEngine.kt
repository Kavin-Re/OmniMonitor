package com.omnimonitor.app.core.resilience

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object EncryptedBackupEngine {
    private val MAGIC_V1 = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 1)
    private val MAGIC_V2 = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 2)
    private const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val CHUNK_SIZE = 64 * 1024
    private const val SQLITE_HEADER = "SQLite format 3\u0000"

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val r = input.read(buf, total, buf.size - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun buildV2Aad(magic: ByteArray, salt: ByteArray, chunkIndex: Int, isFinal: Boolean): ByteArray =
        ByteBuffer.allocate(magic.size + salt.size + 5)
            .put(magic)
            .put(salt)
            .putInt(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()

    fun hasValidSqliteHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        return String(bytes, 0, 16, Charsets.US_ASCII) == SQLITE_HEADER
    }

    fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(raw, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    fun encryptChunked(input: InputStream, output: OutputStream, passphrase: CharArray) {
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val key = deriveKey(passphrase, salt)

        output.write(MAGIC_V2)
        output.write(salt)

        var curBuf = ByteArray(CHUNK_SIZE)
        var curRead = readChunk(input, curBuf)
        var nextBuf = ByteArray(CHUNK_SIZE)
        var chunkIndex = 0
        while (curRead > 0) {
            val nextRead = readChunk(input, nextBuf)
            val isFinal = nextRead <= 0
            val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(buildV2Aad(MAGIC_V2, salt, chunkIndex, isFinal))
            val encrypted = cipher.doFinal(curBuf, 0, curRead)

            output.write(ByteBuffer.allocate(4).putInt(encrypted.size).array())
            output.write(if (isFinal) 1 else 0)
            output.write(iv)
            output.write(encrypted)
            chunkIndex++
            if (isFinal) break
            val tmp = curBuf
            curBuf = nextBuf
            nextBuf = tmp
            curRead = nextRead
        }
        output.write(ByteBuffer.allocate(4).putInt(0).array()) // EOF sentinel
        output.flush()
    }

    private fun readChunk(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    fun decryptChunked(input: InputStream, output: OutputStream, passphrase: CharArray) {
        val magic = ByteArray(MAGIC_V2.size)
        if (readFully(input, magic) != MAGIC_V2.size ||
            (!magic.contentEquals(MAGIC_V2) && !magic.contentEquals(MAGIC_V1))
        ) {
            throw IllegalArgumentException("Invalid OmniMonitor backup header")
        }
        val isV2 = magic.contentEquals(MAGIC_V2)
        val salt = ByteArray(SALT_BYTES)
        if (readFully(input, salt) != SALT_BYTES) {
            throw IllegalArgumentException("Truncated backup salt")
        }
        val key = deriveKey(passphrase, salt)

        val lenBuf = ByteArray(4)
        var chunkIndex = 0
        var sawFinalChunk = false
        while (true) {
            if (readFully(input, lenBuf) != 4) throw IllegalArgumentException("Truncated chunk length")
            val encLen = ByteBuffer.wrap(lenBuf).int
            if (encLen == 0) {
                if (isV2 && chunkIndex > 0 && !sawFinalChunk) {
                    throw IllegalArgumentException("Truncated backup stream: missing final chunk")
                }
                break
            }
            require(encLen in 16..(CHUNK_SIZE + 1024)) { "Invalid chunk size $encLen" }

            val isFinal = if (isV2) {
                val flag = input.read()
                if (flag != 0 && flag != 1) throw IllegalArgumentException("Truncated or invalid chunk flag")
                flag == 1
            } else {
                false
            }

            val iv = ByteArray(IV_BYTES)
            if (readFully(input, iv) != IV_BYTES) throw IllegalArgumentException("Truncated chunk IV")

            val encBytes = ByteArray(encLen)
            if (readFully(input, encBytes) != encLen) throw IllegalArgumentException("Truncated encrypted chunk")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val aad = if (isV2) buildV2Aad(magic, salt, chunkIndex, isFinal) else ByteBuffer.allocate(4).putInt(chunkIndex).array()
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(encBytes)
            output.write(plain)
            if (isFinal) sawFinalChunk = true
            chunkIndex++
        }
        output.flush()
    }

    fun verifyChunked(input: InputStream, passphrase: CharArray): Boolean = runCatching {
        var firstHeader = ByteArray(0)
        decryptChunked(input, object : OutputStream() {
            override fun write(b: Int) {
                if (firstHeader.size < 16) firstHeader += b.toByte()
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (firstHeader.size < 16) {
                    val take = minOf(16 - firstHeader.size, len)
                    firstHeader += b.copyOfRange(off, off + take)
                }
            }
        }, passphrase)
        hasValidSqliteHeader(firstHeader)
    }.getOrDefault(false)

    fun encryptBytes(plain: ByteArray, passphrase: CharArray): ByteArray {
        val out = ByteArrayOutputStream()
        encryptChunked(ByteArrayInputStream(plain), out, passphrase)
        return out.toByteArray()
    }

    fun decryptBytes(cipherBytes: ByteArray, passphrase: CharArray): ByteArray {
        val out = ByteArrayOutputStream()
        decryptChunked(ByteArrayInputStream(cipherBytes), out, passphrase)
        return out.toByteArray()
    }
}

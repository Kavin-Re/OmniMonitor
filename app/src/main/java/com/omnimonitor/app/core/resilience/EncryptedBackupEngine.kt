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
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 1)
    private const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val CHUNK_SIZE = 64 * 1024
    private const val SQLITE_HEADER = "SQLite format 3\u0000"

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

        output.write(MAGIC)
        output.write(salt)

        val buf = ByteArray(CHUNK_SIZE)
        var chunkIndex = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(ByteBuffer.allocate(4).putInt(chunkIndex).array())
            val encrypted = cipher.doFinal(buf, 0, read)

            output.write(ByteBuffer.allocate(4).putInt(encrypted.size).array())
            output.write(iv)
            output.write(encrypted)
            chunkIndex++
        }
        output.write(ByteBuffer.allocate(4).putInt(0).array()) // EOF sentinel
        output.flush()
    }

    fun decryptChunked(input: InputStream, output: OutputStream, passphrase: CharArray) {
        val magic = ByteArray(MAGIC.size)
        if (input.read(magic) != MAGIC.size || !magic.contentEquals(MAGIC)) {
            throw IllegalArgumentException("Invalid OmniMonitor backup header")
        }
        val salt = ByteArray(SALT_BYTES)
        if (input.read(salt) != SALT_BYTES) {
            throw IllegalArgumentException("Truncated backup salt")
        }
        val key = deriveKey(passphrase, salt)

        val lenBuf = ByteArray(4)
        var chunkIndex = 0
        while (true) {
            if (input.read(lenBuf) != 4) throw IllegalArgumentException("Truncated chunk length")
            val encLen = ByteBuffer.wrap(lenBuf).int
            if (encLen == 0) break
            require(encLen in 16..(CHUNK_SIZE + 1024)) { "Invalid chunk size $encLen" }

            val iv = ByteArray(IV_BYTES)
            if (input.read(iv) != IV_BYTES) throw IllegalArgumentException("Truncated chunk IV")

            val encBytes = ByteArray(encLen)
            var totalRead = 0
            while (totalRead < encLen) {
                val r = input.read(encBytes, totalRead, encLen - totalRead)
                if (r <= 0) break
                totalRead += r
            }
            if (totalRead != encLen) throw IllegalArgumentException("Truncated encrypted chunk")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(ByteBuffer.allocate(4).putInt(chunkIndex).array())
            val plain = cipher.doFinal(encBytes)
            output.write(plain)
            chunkIndex++
        }
        output.flush()
    }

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

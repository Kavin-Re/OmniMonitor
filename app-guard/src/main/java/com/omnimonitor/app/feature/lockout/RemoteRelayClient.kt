package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Optional, disabled-by-default encrypted remote relay (e.g. ntfy.sh or self-hosted)
 * for cross-city delivery of already-signed OMNI1 / OMNI_REQ1 tokens.
 * Tokens are AES-256-GCM encrypted using a key derived from the shared pairing secret.
 */
object RemoteRelayClient {
    private const val PREFS = "omni_remote_relay"
    private const val POLLED_KEY = "polled_"
    private const val MAX_POLL_CHARS = 512 * 1024
    private const val POLL_OVERLAP_MS = 2 * 60_000L

    /** Everything since the last successful poll, however long the phone was offline. The relay keeps 12 hours. */
    fun sinceParameter(lastPollServerUtcMs: Long): String =
        if (lastPollServerUtcMs <= 0L) "12h" else ((lastPollServerUtcMs - POLL_OVERLAP_MS) / 1000L).toString()

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
    }

    fun getRelayBaseUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("base_url", "https://ntfy.sh") ?: "https://ntfy.sh"

    fun setRelayBaseUrl(context: Context, url: String) {
        val clean = url.trim().removeSuffix("/")
        if (clean.startsWith("https://")) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("base_url", clean).apply()
        }
    }

    fun deriveTopicName(secretBytes: ByteArray, pairId: String, direction: String = "shared"): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(("RELAY_TOPIC|$pairId|$direction|").toByteArray() + secretBytes)
            .joinToString("") { "%02x".format(it) }
        return "omni-${hash.take(20)}"
    }

    private fun publishDirection(context: Context): String =
        if (ParentCommandEngine.getRole(context) == DeviceRole.ADULT_PARENT) "p2c" else "c2p"

    private fun pollDirection(context: Context): String =
        if (ParentCommandEngine.getRole(context) == DeviceRole.ADULT_PARENT) "c2p" else "p2c"

    fun encryptPayload(secretBytes: ByteArray, plainToken: String): String {
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(("RELAY_KEY|").toByteArray() + secretBytes)
        val key = SecretKeySpec(keyBytes, "AES")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainToken.toByteArray(Charsets.UTF_8))
        return "OMNI_ENC1|" +
            java.util.Base64.getEncoder().encodeToString(iv) + "|" +
            java.util.Base64.getEncoder().encodeToString(ct)
    }

    fun decryptPayload(secretBytes: ByteArray, encrypted: String): String? = runCatching {
        val parts = encrypted.trim().split("|")
        if (parts.size != 3 || parts[0] != "OMNI_ENC1") return null
        val iv = java.util.Base64.getDecoder().decode(parts[1])
        if (iv.size != 12) return null
        val ct = java.util.Base64.getDecoder().decode(parts[2])
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(("RELAY_KEY|").toByteArray() + secretBytes)
        val key = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    fun pushToken(context: Context, plainToken: String): Boolean {
        if (!isEnabled(context)) return false
        val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return false
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return false
        val pairId = ParentCommandEngine.getPairId(context)
        val topic = deriveTopicName(secretBytes, pairId, publishDirection(context))
        val body = encryptPayload(secretBytes, plainToken)
        return runCatching {
            val url = URL("${getRelayBaseUrl(context)}/$topic")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = 4_000
                doOutput = true
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        }.getOrDefault(false)
    }

    fun pollTokens(context: Context): List<String> {
        if (!isEnabled(context)) return emptyList()
        val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return emptyList()
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return emptyList()
        val pairId = ParentCommandEngine.getPairId(context)
        val topic = deriveTopicName(secretBytes, pairId, pollDirection(context))
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val url = URL("${getRelayBaseUrl(context)}/$topic/raw?poll=1&since=${sinceParameter(prefs.getLong(POLLED_KEY + topic, 0L))}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 4_000
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return emptyList()
            }
            val text = conn.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (sb.length < MAX_POLL_CHARS) {
                    val n = reader.read(buf, 0, minOf(buf.size, MAX_POLL_CHARS - sb.length))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
            // The server's own clock, so a wrong clock on this phone cannot skip messages.
            if (conn.date > 0L) prefs.edit().putLong(POLLED_KEY + topic, conn.date).apply()
            conn.disconnect()
            text.lines().mapNotNull { line ->
                if (line.startsWith("OMNI_ENC1|")) decryptPayload(secretBytes, line) else null
            }
        }.getOrDefault(emptyList())
    }

    fun openSseStream(context: Context): HttpURLConnection? {
        if (!isEnabled(context)) return null
        val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return null
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return null
        val pairId = ParentCommandEngine.getPairId(context)
        val topic = deriveTopicName(secretBytes, pairId, pollDirection(context))
        return runCatching {
            val url = URL("${getRelayBaseUrl(context)}/$topic/sse?since=10m")
            (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 90_000
                setRequestProperty("Accept", "text/event-stream")
            }
        }.getOrNull()
    }

    fun decryptSseDataLine(context: Context, dataJson: String): String? {
        val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return null
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return null
        return runCatching {
            val obj = org.json.JSONObject(dataJson)
            val event = obj.optString("event", "message")
            if (event == "keepalive") return null
            val msg = obj.optString("message", "").trim()
            if (msg.isEmpty()) null else decryptPayload(secretBytes, msg)
        }.getOrNull()
    }
}

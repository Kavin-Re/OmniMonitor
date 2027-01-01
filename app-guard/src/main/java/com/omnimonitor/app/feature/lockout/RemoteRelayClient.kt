package com.omnimonitor.app.feature.lockout

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    /** The relay says something every 45 seconds, so this much silence means that the connection is dead. */
    private const val STREAM_SILENCE_MS = 90_000
    private const val MAX_LINE_CHARS = 64 * 1024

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

    /** Where this phone reads, or null when the relay is off or no phone is paired. */
    internal fun channel(context: Context): String? {
        if (!isEnabled(context)) return null
        val secretBytes = secret(context) ?: return null
        return topicUrl(context, secretBytes, pollDirection(context))
    }

    private fun secret(context: Context): ByteArray? =
        ParentCommandEngine.getPairedSecretBase32(context)?.let(TotpEngine::decodeBase32)?.takeIf { it.isNotEmpty() }

    private fun topicUrl(context: Context, secretBytes: ByteArray, direction: String): String =
        "${getRelayBaseUrl(context)}/${deriveTopicName(secretBytes, ParentCommandEngine.getPairId(context), direction)}"

    private fun pollPrefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun since(context: Context, channel: String): String =
        sinceParameter(pollPrefs(context).getLong(POLLED_KEY + channel.substringAfterLast('/'), 0L))

    private fun rememberServerTime(context: Context, channel: String, serverUtcMs: Long) {
        if (serverUtcMs > 0L) pollPrefs(context).edit().putLong(POLLED_KEY + channel.substringAfterLast('/'), serverUtcMs).apply()
    }

    private fun connect(address: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = readTimeoutMs
        }

    /** Null when the relay accepted the call. */
    private fun refusal(conn: HttpURLConnection): RelayResult? = when (conn.responseCode) {
        in 200..299 -> null
        429, 503 -> RelayLimits.onRefused(retryAfterMs(conn.getHeaderField("Retry-After"), System.currentTimeMillis()))
        else -> RelayResult.Failed
    }

    /** Seconds or a date, as HTTP allows both. */
    internal fun retryAfterMs(header: String?, nowUtcMs: Long): Long {
        val text = header?.trim().orEmpty()
        text.toLongOrNull()?.let { return it.coerceIn(0L, 86_400L) * 1_000L }
        return runCatching {
            java.time.ZonedDateTime.parse(text, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowUtcMs
        }.getOrDefault(0L).coerceAtLeast(0L)
    }

    private inline fun call(block: () -> RelayResult): RelayResult {
        RelayLimits.waitMs().takeIf { it > 0L }?.let { return RelayResult.RateLimited(it) }
        return runCatching(block).getOrDefault(RelayResult.Failed).also { if (it is RelayResult.Done) RelayLimits.onAccepted() }
    }

    fun pushToken(context: Context, plainToken: String): RelayResult {
        if (!isEnabled(context)) return RelayResult.Off
        val secretBytes = secret(context) ?: return RelayResult.Off
        return call {
            val conn = connect(topicUrl(context, secretBytes, publishDirection(context)), 4_000)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                conn.outputStream.use { it.write(encryptPayload(secretBytes, plainToken).toByteArray(Charsets.UTF_8)) }
                refusal(conn) ?: RelayResult.Done(emptyList())
            } finally {
                conn.disconnect()
            }
        }
    }

    fun pollTokens(context: Context): RelayResult {
        val channel = channel(context) ?: return RelayResult.Off
        val secretBytes = secret(context) ?: return RelayResult.Off
        return call {
            val conn = connect("$channel/raw?poll=1&since=${since(context, channel)}", 4_000)
            try {
                refusal(conn)?.let { return@call it }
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
                rememberServerTime(context, channel, conn.date)
                RelayResult.Done(
                    text.lines().mapNotNull { line -> if (line.startsWith("OMNI_ENC1|")) decryptPayload(secretBytes, line) else null }
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Keeps one connection open and gives every message to [onToken], until the relay ends it or the caller is cancelled. */
    suspend fun listen(context: Context, onToken: suspend (String) -> Unit): RelayResult = coroutineScope {
        val channel = channel(context) ?: return@coroutineScope RelayResult.Off
        RelayLimits.waitMs().takeIf { it > 0L }?.let { return@coroutineScope RelayResult.RateLimited(it) }
        val conn = runCatching { connect("$channel/sse?since=${since(context, channel)}", STREAM_SILENCE_MS) }.getOrNull()
            ?: return@coroutineScope RelayResult.Failed
        conn.setRequestProperty("Accept", "text/event-stream")
        // A blocked read does not notice a cancelled coroutine, only a closed connection.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { conn.disconnect() } }
        }
        try {
            refusal(conn)?.let { return@coroutineScope it }
            conn.inputStream.bufferedReader().use { reader ->
                while (isActive) {
                    val line = reader.readLine() ?: break
                    if (line.length > MAX_LINE_CHARS) break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    decryptSseDataLine(context, data)?.let { onToken(it) }
                    val serverSeconds = runCatching { org.json.JSONObject(data).optLong("time") }.getOrDefault(0L)
                    rememberServerTime(context, channel, serverSeconds * 1_000L)
                }
            }
            RelayResult.Done(emptyList())
        } catch (e: Exception) {
            // Closing a connection that is just being opened can end it with any error.
            ensureActive()
            if (e is IOException) RelayResult.Failed else throw e
        } finally {
            closer.cancel()
        }
    }

    fun decryptSseDataLine(context: Context, dataJson: String): String? {
        val secretBytes = secret(context) ?: return null
        return runCatching {
            val obj = org.json.JSONObject(dataJson)
            val event = obj.optString("event", "message")
            if (event == "keepalive") return null
            val msg = obj.optString("message", "").trim()
            if (msg.isEmpty()) null else decryptPayload(secretBytes, msg)
        }.getOrNull()
    }
}

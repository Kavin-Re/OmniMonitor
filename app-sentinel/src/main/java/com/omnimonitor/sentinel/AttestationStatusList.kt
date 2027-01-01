package com.omnimonitor.sentinel

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.X509Certificate
import org.json.JSONObject

/**
 * Google's public list of attestation certificates it no longer trusts, for example because a key leaked. The whole
 * list is downloaded, so Google does not learn which certificate this phone has.
 */
class AttestationStatusList(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val enabled: () -> Boolean = { true },
    private val download: () -> Download?
) {
    data class Download(val body: String, val maxAgeMs: Long)

    private var lastTryMs: Long? = null

    /** A certificate on the list makes the statement worthless, whatever it says. */
    @Synchronized
    fun check(status: KeyAttestationStatus): KeyAttestationStatus {
        if (status.chainSerials.isEmpty()) return status
        var bad = saved()
        if (enabled() && !isFresh()) bad = refresh() ?: bad
        if (bad != null && status.chainSerials.any { it in bad }) {
            return status.copy(
                trust = BootTrust.FAILED,
                detail = "Google no longer trusts the key that signed this phone's boot state, so the boot state may be forged.",
                revoked = true
            )
        }
        return if (bad != null && isFresh()) status else status.copy(detail = "${status.detail} $NOT_CHECKED")
    }

    /** The end of the list's validity is kept as the time of the file. */
    private fun isFresh() = file.exists() && file.lastModified() - now() in 1..MAX_KEEP_MS

    private fun saved(): Set<String>? = if (file.exists()) runCatching { parse(file.readText()) }.getOrNull() else null

    private fun refresh(): Set<String>? {
        if (lastTryMs?.let { now() - it in 0 until RETRY_MS } == true) return null
        lastTryMs = now()
        return runCatching {
            val answer = download() ?: return null
            val list = parse(answer.body)
            val part = File(file.path + ".part")
            part.writeText(answer.body)
            check(part.renameTo(file)) { "not saved" }
            file.setLastModified(now() + answer.maxAgeMs.coerceIn(MIN_KEEP_MS, MAX_KEEP_MS))
            lastTryMs = null
            list
        }.getOrNull()
    }

    companion object {
        const val NOT_CHECKED = "Revocation not checked."
        private const val ADDRESS = "https://android.googleapis.com/attestation/status"
        private const val PREFS = "omnisentinel_boot"
        private const val KEY_ENABLED = "check_revocation"
        private const val HOUR_MS = 60 * 60_000L
        private const val MIN_KEEP_MS = HOUR_MS
        private const val MAX_KEEP_MS = 7 * FindingSink.DAY_MS
        private const val RETRY_MS = 30 * 60_000L
        private const val MAX_BYTES = 8 * 1024 * 1024

        /** Throws when this is not such a list. Google writes some numbers as hex and the older ones as decimal. */
        internal fun parse(json: String): Set<String> {
            val entries = JSONObject(json).getJSONObject("entries")
            return entries.keys().asSequence()
                .filter { entries.getJSONObject(it).getString("status").uppercase() in setOf("REVOKED", "SUSPENDED") }
                .mapTo(mutableSetOf()) { it.lowercase().trimStart('0') }
        }

        /** Both ways in which the list may write the number of [certificate]. */
        internal fun serials(certificate: X509Certificate): List<String> =
            listOf(certificate.serialNumber.toString(16), certificate.serialNumber.toString(10)).distinct()

        internal fun maxAgeMs(cacheControl: String?): Long =
            Regex("""max-age=(\d{1,9})""").find(cacheControl.orEmpty())?.groupValues?.get(1)?.let { it.toLong() * 1000L } ?: FindingSink.DAY_MS

        fun isEnabled(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

        fun setEnabled(context: Context, on: Boolean) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

        fun create(context: Context): AttestationStatusList {
            val app = context.applicationContext
            return AttestationStatusList(File(app.noBackupFilesDir, "attestation_status.json"), enabled = { isEnabled(app) }, download = ::fetch)
        }

        private fun fetch(): Download? {
            val connection = URL(ADDRESS).openConnection() as HttpURLConnection
            return try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("User-Agent", "Android") // Without it, Android adds the phone's model.
                if (connection.responseCode != 200) return null
                val bytes = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        if (out.size() > MAX_BYTES) return null
                    }
                    out.toByteArray()
                }
                Download(String(bytes), maxAgeMs(connection.getHeaderField("Cache-Control")))
            } finally {
                connection.disconnect()
            }
        }
    }
}

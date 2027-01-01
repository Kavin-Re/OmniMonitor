package com.omnimonitor.sentinel

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the security chip's answer for a day, because each question makes a new key. A restart, an update or a new
 * security patch asks again.
 */
class BootCheck(
    private val prefs: SharedPreferences,
    private val system: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
    private val ask: () -> KeyAttestationStatus
) {
    @Synchronized
    fun status(): KeyAttestationStatus {
        val key = system()
        saved(key)?.let { return it }
        val fresh = ask()
        // An error of the key store may be gone in the next scan. Everything else is an answer.
        if (!fresh.noAnswer) prefs.edit().putString(KEY, toJson(fresh, key)).apply()
        return fresh
    }

    private fun saved(key: String): KeyAttestationStatus? = runCatching {
        val json = JSONObject(prefs.getString(KEY, null) ?: return null)
        if (json.getString("system") != key || now() - json.getLong("at") !in 0 until FindingSink.DAY_MS) return null
        KeyAttestationStatus(
            trust = BootTrust.valueOf(json.getString("trust")),
            detail = json.getString("detail"),
            insideSecureHardware = json.getBoolean("secure"),
            verifiedBootFromTee = json.optString("boot").ifEmpty { null },
            deviceLockedFromTee = if (json.has("locked")) json.getBoolean("locked") else null,
            chainSerials = json.getJSONArray("serials").let { array -> List(array.length()) { array.getString(it) } }
        )
    }.getOrNull()

    private fun toJson(status: KeyAttestationStatus, key: String) = JSONObject()
        .put("system", key).put("at", now())
        .put("trust", status.trust.name).put("detail", status.detail).put("secure", status.insideSecureHardware)
        .put("boot", status.verifiedBootFromTee).put("locked", status.deviceLockedFromTee)
        .put("serials", JSONArray(status.chainSerials)).toString()

    companion object {
        private const val KEY = "boot_check"

        fun create(context: Context): BootCheck {
            val app = context.applicationContext
            return BootCheck(
                prefs = app.getSharedPreferences("omnisentinel_boot", Context.MODE_PRIVATE),
                system = {
                    val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
                    "$boot/${Build.TIME}/${Build.VERSION.SECURITY_PATCH}"
                },
                ask = { BootAttestation.check(app) }
            )
        }
    }
}

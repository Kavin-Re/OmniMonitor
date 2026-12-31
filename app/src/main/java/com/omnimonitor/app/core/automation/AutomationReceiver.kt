package com.omnimonitor.app.core.automation

import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.omnimonitor.app.core.monitoring.LiveMonitorService
import com.omnimonitor.app.core.monitoring.TelemetryHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Typed Automation Contract for Tasker, Termux, and adb.
 * Disabled by default; gated behind an opt-in constant-time secret token.
 */
class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (!isEnabled(context)) {
            if (isOrderedBroadcast) {
                resultCode = Activity.RESULT_CANCELED
                resultData = "{\"error\":\"AUTOMATION_DISABLED\"}"
            }
            return
        }

        val expected = getToken(context)
        val provided = intent.getStringExtra(EXTRA_TOKEN)
        if (!verifyToken(expected, provided)) {
            if (isOrderedBroadcast) {
                resultCode = Activity.RESULT_CANCELED
                resultData = "{\"error\":\"UNAUTHORIZED_TOKEN\"}"
            }
            return
        }

        when (action) {
            ACTION_GET_SNAPSHOT -> {
                if (!isOrderedBroadcast) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val sample = withTimeout(8_000L) { TelemetryHub.get(context).current() }
                        val json = JSONObject().apply {
                            put("batteryPercent", sample.battery.levelPercent)
                            put("batteryStatus", sample.battery.statusLabel)
                            put("powerWatts", sample.battery.powerWatts)
                            put("activeTransport", sample.radio.activeTransport)
                            put("mobileBytes24h", sample.network.mobileBytes24h)
                            put("wifiBytes24h", sample.network.wifiBytes24h)
                        }
                        pending.setResultCode(Activity.RESULT_OK)
                        pending.setResultData(json.toString())
                    } catch (_: Exception) {
                        pending.setResultCode(Activity.RESULT_CANCELED)
                        pending.setResultData("{\"error\":\"SAMPLE_FAILED\"}")
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_TOGGLE_LIVE_MONITOR -> {
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, true)
                val svcIntent = Intent(context, LiveMonitorService::class.java).apply {
                    this.action = if (enable) LiveMonitorService.ACTION_START else LiveMonitorService.ACTION_STOP
                }
                var started = enable
                var errorReason: String? = null
                try {
                    if (enable) context.startForegroundService(svcIntent) else context.startService(svcIntent)
                } catch (e: Throwable) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        started = false
                        errorReason = "FGS_START_NOT_ALLOWED"
                    } else {
                        started = false
                        errorReason = e.javaClass.simpleName
                    }
                }
                if (isOrderedBroadcast) {
                    resultCode = if (errorReason == null) Activity.RESULT_OK else Activity.RESULT_CANCELED
                    resultData = if (errorReason == null) {
                        "{\"liveMonitor\":$started}"
                    } else {
                        "{\"liveMonitor\":false,\"error\":\"$errorReason\"}"
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_GET_SNAPSHOT = "com.omnimonitor.app.ACTION_GET_SNAPSHOT"
        const val ACTION_TOGGLE_LIVE_MONITOR = "com.omnimonitor.app.ACTION_TOGGLE_LIVE_MONITOR"
        const val EXTRA_ENABLE = "extra_enable"
        const val EXTRA_TOKEN = "extra_token"

        private const val PREFS = "omni_automation"
        private const val KEY_ENABLED = "automation_enabled"
        private const val KEY_TOKEN = "automation_token"

        fun isEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
        }

        fun setEnabled(context: Context, enabled: Boolean): String? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var token = prefs.getString(KEY_TOKEN, null)
            if (enabled && token.isNullOrBlank()) {
                token = generateToken()
            }
            prefs.edit()
                .putBoolean(KEY_ENABLED, enabled)
                .apply { if (token != null) putString(KEY_TOKEN, token) }
                .apply()
            return token
        }

        fun getToken(context: Context): String? {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)
        }

        fun rotateToken(context: Context): String {
            val token = generateToken()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_TOKEN, token).apply()
            return token
        }

        fun verifyToken(expected: String?, provided: String?): Boolean {
            if (expected.isNullOrBlank() || provided.isNullOrBlank()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8)
            )
        }

        private fun generateToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

package com.omnimonitor.app.core.monitoring

import android.app.ActivityManager
import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.shizuku.ShizukuBridge

enum class MonitorTask(val id: String) {
    LIVE_FOREGROUND_TELEMETRY("live_fgs"),
    USAGE_INGESTION("usage_ingestion"),
    PACKAGE_INVENTORY("package_inventory"),
    BATTERY_SAMPLER("battery_sampler"),
    NETWORK_SAMPLER("network_sampler")
}

enum class FailureCode {
    FGS_START_BLOCKED,
    SHIZUKU_BINDER_DEAD,
    USAGE_ACCESS_REVOKED,
    NOTIFICATION_LISTENER_UNBOUND,
    VPN_TUNNEL_REVOKED,
    NETWORK_STATS_RESTRICTED,
    READ_LOGS_RESTRICTED,
    DATABASE_ERROR,
    LOW_RESOURCE_PRESSURE
}

data class FailureDetection(
    val code: FailureCode,
    val message: String,
    val recoverable: Boolean = true
)

class MonitorRuntime(private val context: Context) {
    @Volatile
    var shizukuBinderDied: Boolean = false
        private set

    @Volatile
    var lastFgsBlockedReason: String? = null
        private set

    init {
        ShizukuBridge.registerDeathRecipient {
            shizukuBinderDied = true
        }
    }

    fun startForegroundMonitorSafely(): Boolean {
        return try {
            val intent = Intent(context, LiveMonitorService::class.java).apply {
                action = LiveMonitorService.ACTION_START
            }
            context.startForegroundService(intent)
            lastFgsBlockedReason = null
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                lastFgsBlockedReason = "ForegroundServiceStartNotAllowedException: ${e.message}"
            } else {
                lastFgsBlockedReason = e.message ?: e.javaClass.simpleName
            }
            false
        }
    }

    fun stopForegroundMonitor() {
        try {
            context.startService(
                Intent(context, LiveMonitorService::class.java).apply {
                    action = LiveMonitorService.ACTION_STOP
                }
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Runs the 9 Sprint-0 failure detectors against current device state and capabilities.
     */
    fun runFailureDetectors(
        diagnostics: List<ApiDiagnosticItem>,
        vpnShouldBeActive: Boolean,
        vpnActuallyActive: Boolean,
        dbError: String?
    ): List<FailureDetection> {
        val failures = mutableListOf<FailureDetection>()

        // 1. FGS Start Blocked
        lastFgsBlockedReason?.let {
            failures += FailureDetection(FailureCode.FGS_START_BLOCKED, it)
        }
        // 2. Shizuku Binder Dead
        if (shizukuBinderDied) {
            failures += FailureDetection(FailureCode.SHIZUKU_BINDER_DEAD, "Shizuku binder died unexpectedly")
        }
        // 3. Usage Access Revoked
        if (diagnostics.any { it.name == "UsageStats & UsageEvents" && it.state != CapabilityState.AVAILABLE }) {
            failures += FailureDetection(FailureCode.USAGE_ACCESS_REVOKED, "Usage Access not granted")
        }
        // 4. Notification Listener Unbound
        if (diagnostics.any { it.name == "Notification Listener" && it.state != CapabilityState.AVAILABLE }) {
            failures += FailureDetection(FailureCode.NOTIFICATION_LISTENER_UNBOUND, "Notification Listener not bound")
        }
        // 5. VPN Tunnel Revoked
        if (vpnShouldBeActive && !vpnActuallyActive) {
            failures += FailureDetection(FailureCode.VPN_TUNNEL_REVOKED, "Local VPN tunnel inactive despite rules")
        }
        // 6. NetworkStatsManager / UID_TETHERING Restricted
        if (diagnostics.any { it.name == "UID_TETHERING Accounting" && it.state == CapabilityState.RESTRICTED }) {
            failures += FailureDetection(FailureCode.NETWORK_STATS_RESTRICTED, "UID_TETHERING accounting restricted")
        }
        // 7. READ_LOGS Restricted
        if (diagnostics.any { it.name == "System Logcat (READ_LOGS)" && it.state == CapabilityState.RESTRICTED }) {
            failures += FailureDetection(FailureCode.READ_LOGS_RESTRICTED, "System logcat restricted to app-only logs")
        }
        // 8. Database / Migration Error
        if (!dbError.isNullOrBlank()) {
            failures += FailureDetection(FailureCode.DATABASE_ERROR, dbError, recoverable = false)
        }
        // 9. Low Memory or Low Storage Pressure
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeMb = stat.availableBytes / (1024L * 1024L)
        if (memInfo.lowMemory || freeMb < 512L) {
            failures += FailureDetection(
                FailureCode.LOW_RESOURCE_PRESSURE,
                "lowMemory=${memInfo.lowMemory}, freeStorage=${freeMb}MB"
            )
        }

        return failures
    }
}

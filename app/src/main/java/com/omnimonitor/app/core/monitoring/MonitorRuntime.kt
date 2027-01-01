package com.omnimonitor.app.core.monitoring

import android.app.ActivityManager
import android.content.Context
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

/** [userCanFix]: false for what Android keeps from every normal app, and for what another rule already counts. */
enum class FailureCode(val userCanFix: Boolean) {
    FGS_START_BLOCKED(true),
    SHIZUKU_BINDER_DEAD(false),
    USAGE_ACCESS_REVOKED(true),
    NOTIFICATION_LISTENER_UNBOUND(true),
    VPN_TUNNEL_REVOKED(true),
    NETWORK_STATS_RESTRICTED(false),
    READ_LOGS_RESTRICTED(false),
    DATABASE_ERROR(false),
    LOW_RESOURCE_PRESSURE(false)
}

data class FailureDetection(
    val code: FailureCode,
    val message: String,
    val recoverable: Boolean = true
)

class MonitorRuntime(
    private val context: Context,
    watchShizuku: ((Boolean) -> Unit) -> Unit = ShizukuBridge::watchBinder
) {
    @Volatile
    var shizukuBinderDied: Boolean = false
        private set

    init {
        watchShizuku { alive -> shizukuBinderDied = !alive }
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
        if (LiveMonitorControl.isPaused(context)) {
            failures += FailureDetection(FailureCode.FGS_START_BLOCKED, "Live Monitor is paused. Open the app to resume it")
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

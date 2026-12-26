package com.omnimonitor.app.core.diagnostics

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Process
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.shizuku.ShizukuBridge

enum class CapabilityState {
    AVAILABLE,
    NEEDS_ACCESS,
    RESTRICTED,
    UNAVAILABLE
}

data class ApiDiagnosticItem(
    val name: String,
    val category: String,
    val state: CapabilityState,
    val detail: String
)

object ApiCapabilityChecker {
    fun runDiagnostics(context: Context): List<ApiDiagnosticItem> {
        val caps = PermissionChecker.inspect(context)
        val items = mutableListOf<ApiDiagnosticItem>()

        // 1. Usage Access
        items += ApiDiagnosticItem(
            name = "UsageStats & UsageEvents",
            category = "Usage Intelligence",
            state = if (caps.hasUsageStats) CapabilityState.AVAILABLE else CapabilityState.NEEDS_ACCESS,
            detail = if (caps.hasUsageStats) "Granted via Usage Access" else "Grant in Usage Access Settings"
        )

        // 2. NetworkStatsManager & UID_TETHERING
        items += checkTetheringAccounting(context, caps.hasUsageStats)

        // 3. Notification Listener
        items += ApiDiagnosticItem(
            name = "Notification Listener",
            category = "Notifications",
            state = if (caps.hasNotificationListener) CapabilityState.AVAILABLE else CapabilityState.NEEDS_ACCESS,
            detail = if (caps.hasNotificationListener) "Service bound & active" else "Enable in Notification Access"
        )

        // 4. Battery Current (uA)
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val currentUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        items += ApiDiagnosticItem(
            name = "Battery Current (uA)",
            category = "Battery",
            state = if (currentUa != Int.MIN_VALUE) CapabilityState.AVAILABLE else CapabilityState.RESTRICTED,
            detail = if (currentUa != Int.MIN_VALUE) "Live reading: $currentUa uA" else "Hardware current property unsupported"
        )

        // 5. CPU Standard Mode
        val cpuMs = Process.getElapsedCpuTime()
        items += ApiDiagnosticItem(
            name = "App CPU Time (Standard)",
            category = "CPU & Diagnostics",
            state = if (cpuMs >= 0L) CapabilityState.AVAILABLE else CapabilityState.UNAVAILABLE,
            detail = "Process.getElapsedCpuTime() = ${cpuMs} ms (system-wide CPU requires extended mode)"
        )

        // 6. Sensors Discovery
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensorCount = sm.getSensorList(android.hardware.Sensor.TYPE_ALL).size
        items += ApiDiagnosticItem(
            name = "Hardware Sensors",
            category = "Sensors",
            state = if (sensorCount > 0) CapabilityState.AVAILABLE else CapabilityState.UNAVAILABLE,
            detail = "$sensorCount physical/virtual sensors discovered"
        )

        // 7. System Logs (READ_LOGS)
        items += ApiDiagnosticItem(
            name = "System Logcat (READ_LOGS)",
            category = "System Logs",
            state = if (caps.hasReadLogs) CapabilityState.AVAILABLE else CapabilityState.RESTRICTED,
            detail = if (caps.hasReadLogs) "READ_LOGS granted (ADB/Shizuku)" else "App-only logs in Standard mode"
        )

        // 8. Shizuku Presence & Binder
        val shizuku = ShizukuBridge.inspect(context)
        items += ApiDiagnosticItem(
            name = "Shizuku Bridge",
            category = "Extended Diagnostics",
            state = when {
                shizuku.hasPermission -> CapabilityState.AVAILABLE
                shizuku.isBinderAlive -> CapabilityState.NEEDS_ACCESS
                else -> CapabilityState.UNAVAILABLE
            },
            detail = when {
                shizuku.hasPermission -> "Shizuku binder alive & authorized"
                shizuku.isBinderAlive -> "Shizuku running — tap Settings to grant access"
                shizuku.isInstalled -> "Shizuku installed but service not running"
                else -> "Not installed (optional for Extended Mode)"
            }
        )

        return items
    }

    private fun checkTetheringAccounting(context: Context, hasUsageStats: Boolean): ApiDiagnosticItem {
        if (!hasUsageStats) {
            return ApiDiagnosticItem(
                name = "UID_TETHERING Accounting",
                category = "Hotspot & Data",
                state = CapabilityState.NEEDS_ACCESS,
                detail = "Requires Usage Access to query NetworkStatsManager"
            )
        }
        val hasTelephony = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY)
        if (!hasTelephony) {
            return ApiDiagnosticItem(
                name = "UID_TETHERING Accounting",
                category = "Hotspot & Data",
                state = CapabilityState.AVAILABLE,
                detail = "Wi-Fi-only device (cellular tethering N/A)"
            )
        }
        return try {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val end = System.currentTimeMillis()
            val start = end - 24L * 60 * 60 * 1000L
            val stats = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, start, end)
            var foundTetherBucket = false
            var tetherBytes = 0L
            try {
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    if (bucket.uid == NetworkStats.Bucket.UID_TETHERING) {
                        foundTetherBucket = true
                        tetherBytes += bucket.rxBytes + bucket.txBytes
                    }
                }
            } finally {
                stats.close()
            }
            ApiDiagnosticItem(
                name = "UID_TETHERING Accounting",
                category = "Hotspot & Data",
                state = CapabilityState.AVAILABLE,
                detail = if (foundTetherBucket) "Tethering bucket readable ($tetherBytes B in 24h)" else "No active tethering in 24h window"
            )
        } catch (e: Exception) {
            ApiDiagnosticItem(
                name = "UID_TETHERING Accounting",
                category = "Hotspot & Data",
                state = CapabilityState.RESTRICTED,
                detail = "Query restricted: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}

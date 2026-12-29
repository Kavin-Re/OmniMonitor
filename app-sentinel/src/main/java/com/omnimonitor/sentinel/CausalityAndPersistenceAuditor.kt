package com.omnimonitor.sentinel

import android.app.admin.DevicePolicyManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import java.security.KeyStore

data class PersistenceRiskItem(
    val category: String,
    val subject: String,
    val detail: String,
    val severity: SurveillanceSeverity,
    val appLabel: String? = null
)

data class CausalityBurst(
    val packageName: String,
    val sensorTimestampMs: Long,
    val postSessionTxBytes: Long,
    val detail: String
)

data class PersistenceAuditReport(
    val timestampMs: Long,
    val risks: List<PersistenceRiskItem>,
    val causalityBursts: List<CausalityBurst>
)

/**
 * Audits persistence vectors (sideloaded/debuggable apps, DeviceAdmins, NotificationListeners,
 * active VPNs, user-installed CA certs in AndroidCAStore) and correlates sensor/usage wakeups
 * with post-session NetworkStatsManager TX bursts.
 */
object CausalityAndPersistenceAuditor {
    fun runAudit(
        context: Context,
        recentSensorEvents: List<SensorActivationEvent> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): PersistenceAuditReport {
        val risks = mutableListOf<PersistenceRiskItem>()
        val pm = context.packageManager

        // 1. Sideloaded & debuggable non-system apps
        val installed = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
        installed.forEach { app ->
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem || app.packageName == context.packageName) return@forEach

            val appLabel = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
            val isDebuggable = (app.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (isDebuggable) {
                risks += PersistenceRiskItem(
                    category = "DEBUGGABLE_APP",
                    subject = app.packageName,
                    detail = "$appLabel has debug mode (FLAG_DEBUGGABLE) turned on",
                    severity = SurveillanceSeverity.WARNING,
                    appLabel = appLabel
                )
            }

            val installer = getInstallerPackage(pm, app.packageName)
            if (installer == null || installer == "com.android.packageinstaller" || installer == "com.google.android.packageinstaller" || installer == "com.samsung.android.packageinstaller") {
                val sourceLabel = AppIdentityInspector.humanInstallerLabel(installer)
                risks += PersistenceRiskItem(
                    category = "SIDELOADED_APP",
                    subject = app.packageName,
                    detail = "Installed outside Play/Galaxy Store ($sourceLabel)",
                    severity = SurveillanceSeverity.INFO,
                    appLabel = appLabel
                )
            }
        }

        // 2. Active Device Admins
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        runCatching { dpm?.activeAdmins.orEmpty() }.getOrDefault(emptyList()).forEach { admin: ComponentName ->
            risks += PersistenceRiskItem(
                category = "DEVICE_ADMIN",
                subject = admin.packageName,
                detail = "Active DeviceAdmin component: ${admin.className}",
                severity = SurveillanceSeverity.WARNING
            )
        }

        // 3. Enabled NotificationListeners
        val enabledNotif = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        enabledNotif.split(":").filter { it.isNotBlank() }.forEach { comp ->
            val pkg = comp.substringBefore("/")
            if (pkg != context.packageName) {
                risks += PersistenceRiskItem(
                    category = "NOTIFICATION_LISTENER",
                    subject = pkg,
                    detail = "Can read all incoming notifications: $comp",
                    severity = SurveillanceSeverity.INFO
                )
            }
        }

        // 4. Active VPNs (excluding OmniMonitor/OmniSentinel self)
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching {
            cm?.allNetworks.orEmpty().any { net ->
                cm?.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false).let { vpnUp ->
            if (vpnUp && !LocalFirewallVpnService.state.value.isActive) {
                risks += PersistenceRiskItem(
                    category = "ACTIVE_VPN",
                    subject = "NetworkCapabilities.TRANSPORT_VPN",
                    detail = "Another VPN tunnel (outside ATIS) is intercepting device traffic",
                    severity = SurveillanceSeverity.INFO
                )
            }
        }

        // 5. User-installed CA certificates in AndroidCAStore
        val userCas = countUserCaCerts()
        if (userCas > 0) {
            risks += PersistenceRiskItem(
                category = "USER_CA_CERT",
                subject = "AndroidCAStore",
                detail = "$userCas user-installed CA certificate(s) present (MITM TLS interception risk)",
                severity = SurveillanceSeverity.CRITICAL
            )
        }

        // 6. Causality correlation: UsageEvents wakeup -> sensor activation -> post-session TX burst
        val bursts = correlatePostSensorTxBursts(context, recentSensorEvents, nowMs)

        return PersistenceAuditReport(
            timestampMs = nowMs,
            risks = risks,
            causalityBursts = bursts
        )
    }

    private fun correlatePostSensorTxBursts(
        context: Context,
        sensorEvents: List<SensorActivationEvent>,
        nowMs: Long
    ): List<CausalityBurst> {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return emptyList()
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return emptyList()
        val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager ?: return emptyList()

        val recentForegroundPkgs = mutableSetOf<String>()
        runCatching {
            val events = usm.queryEvents(nowMs - 15 * 60_000L, nowMs)
            val ev = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && !ev.packageName.isNullOrBlank()) {
                    recentForegroundPkgs += ev.packageName
                }
            }
        }

        val results = mutableListOf<CausalityBurst>()
        val windowStart = nowMs - 10 * 60_000L
        sensorEvents.take(10).forEach { se ->
            val pkg = se.attributedPackage ?: return@forEach
            val uid = runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: return@forEach
            val txBytes = queryUidTxBytes(nsm, uid, se.timestampMs.coerceAtLeast(windowStart), nowMs)
            if (txBytes >= 64 * 1024L) {
                results += CausalityBurst(
                    packageName = pkg,
                    sensorTimestampMs = se.timestampMs,
                    postSessionTxBytes = txBytes,
                    detail = "${se.sensorType} followed by ${txBytes / 1024} KB TX (fg=${pkg in recentForegroundPkgs})"
                )
            }
        }
        return results
    }

    @Suppress("DEPRECATION")
    private fun queryUidTxBytes(nsm: NetworkStatsManager, uid: Int, startMs: Long, endMs: Long): Long {
        if (endMs <= startMs) return 0L
        var total = 0L
        val bucket = NetworkStats.Bucket()
        listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE).forEach { netType ->
            var stats: NetworkStats? = null
            try {
                stats = nsm.queryDetailsForUid(netType, null, startMs, endMs, uid)
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    total += bucket.txBytes
                }
            } catch (_: Exception) {
            } finally {
                runCatching { stats?.close() }
            }
        }
        return total
    }

    private fun countUserCaCerts(): Int = runCatching {
        val ks = KeyStore.getInstance("AndroidCAStore")
        ks.load(null, null)
        var count = 0
        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (alias.startsWith("user:")) count++
        }
        count
    }.getOrDefault(0)

    private fun getInstallerPackage(pm: PackageManager, pkg: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(pkg).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg)
        }
    }.getOrNull()
}

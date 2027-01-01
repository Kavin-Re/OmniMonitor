package com.omnimonitor.sentinel

import android.Manifest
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
import android.view.inputmethod.InputMethodManager
import com.omnimonitor.app.core.FamilyApps
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import java.security.KeyStore

data class PersistenceRiskItem(
    val category: String,
    val subject: String,
    val detail: String,
    val severity: SurveillanceSeverity,
    val appLabel: String? = null,
    /** Changes when the same problem gets a different shape, such as one more permission. */
    val fingerprint: String = ""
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
    private val TITLES = mapOf(
        "DEBUGGABLE_APP" to "App with developer access",
        "HIDDEN_ICON_SURVEILLANCE" to "Hidden app with sensitive access",
        "SURVEILLANCE_PERM_COMBO" to "App with camera, microphone and location",
        "GESTURE_CAPABLE_A11Y" to "App can tap for you",
        "DEVICE_ADMIN" to "App has device admin rights",
        "USER_CA_CERT" to "Extra certificate can read secure traffic",
        "NETWORK_IME" to "Keyboard with internet access",
        "HTTP_PROXY" to "Traffic goes through a proxy"
    )
    const val FAMILY_PROTECTION = "FAMILY_PROTECTION"
    val CATEGORIES: Set<String> = TITLES.keys

    fun title(category: String): String = TITLES[category] ?: category

    fun runAudit(
        context: Context,
        recentSensorEvents: List<SensorActivationEvent> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): PersistenceAuditReport {
        val risks = mutableListOf<PersistenceRiskItem>()
        val pm = context.packageManager

        val sensitivePerms = setOf(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.READ_SMS,
            android.Manifest.permission.RECEIVE_SMS,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.READ_CALL_LOG
        )

        // 1. Sideloaded, debuggable, and hidden-icon surveillance non-system apps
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
                    detail = "$appLabel has developer debug mode enabled",
                    severity = SurveillanceSeverity.WARNING,
                    appLabel = appLabel
                )
            }

            val installer = AppSource.installerOf(pm, app.packageName)
            val isSideloaded = !AppSource.isTrusted(context, installer)
            if (isSideloaded) {
                val sourceLabel = AppIdentityInspector.humanInstallerLabel(installer)
                risks += PersistenceRiskItem(
                    category = "SIDELOADED_APP",
                    subject = app.packageName,
                    detail = "Installed outside Play/Galaxy Store ($sourceLabel)",
                    severity = SurveillanceSeverity.INFO,
                    appLabel = appLabel
                )
            }

            val hasLauncher = runCatching { pm.getLaunchIntentForPackage(app.packageName) != null }.getOrDefault(true)
            val pkgInfo = runCatching { pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
            val reqPerms = pkgInfo?.requestedPermissions ?: emptyArray()
            val reqFlags = pkgInfo?.requestedPermissionsFlags ?: IntArray(0)
            val grantedPerms = reqPerms.indices.mapNotNull { i ->
                val granted = i < reqFlags.size && (reqFlags[i] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                if (granted) reqPerms[i] else null
            }.toSet()
            val grantedSensitive = grantedPerms.filter { it in sensitivePerms }.map { it.substringAfterLast('.') }
            if (!hasLauncher && grantedSensitive.isNotEmpty()) {
                risks += PersistenceRiskItem(
                    category = "HIDDEN_ICON_SURVEILLANCE",
                    subject = app.packageName,
                    detail = "$appLabel has no launcher icon and holds ${grantedSensitive.joinToString(", ")}",
                    severity = if (isSideloaded) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING,
                    appLabel = appLabel,
                    fingerprint = grantedSensitive.sorted().joinToString(",")
                )
            }
            if (android.Manifest.permission.CAMERA in grantedPerms &&
                android.Manifest.permission.RECORD_AUDIO in grantedPerms &&
                android.Manifest.permission.ACCESS_FINE_LOCATION in grantedPerms
            ) {
                risks += PersistenceRiskItem(
                    category = "SURVEILLANCE_PERM_COMBO",
                    subject = app.packageName,
                    detail = "$appLabel holds Camera + Microphone + Fine Location simultaneously",
                    severity = if (isSideloaded) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING,
                    appLabel = appLabel
                )
            }
        }

        /** What OmniGuard may do here. It is always shown, because a stalker could have installed it too. */
        val familyRights = mutableMapOf<String, MutableList<String>>()

        // 1b. Non-system AccessibilityServices capable of performing UI gestures (auto-click risk)
        val a11yMgr = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
        runCatching {
            a11yMgr?.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
        }.getOrDefault(emptyList()).forEach { info ->
            val svcApp = info.resolveInfo?.serviceInfo?.applicationInfo ?: return@forEach
            val isSys = (svcApp.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (FamilyApps.isOurs(context, svcApp.packageName)) {
                familyRights.getOrPut(svcApp.packageName) { mutableListOf() } += "Accessibility (sees which app is open)"
            } else if (!isSys && svcApp.packageName != context.packageName &&
                (info.capabilities and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
            ) {
                val label = runCatching { pm.getApplicationLabel(svcApp).toString() }.getOrDefault(svcApp.packageName)
                risks += PersistenceRiskItem(
                    category = "GESTURE_CAPABLE_A11Y",
                    subject = svcApp.packageName,
                    detail = "$label has Accessibility gesture-injection capability",
                    severity = SurveillanceSeverity.WARNING,
                    appLabel = label
                )
            }
        }

        // 1c. Secondary User Profiles (Work Profile / Dual Apps / Android 15 Private Space)
        val userMgr = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        val profileCount = runCatching { userMgr?.userProfiles?.size ?: 1 }.getOrDefault(1)
        if (profileCount > 1) {
            risks += PersistenceRiskItem(
                category = "SECONDARY_USER_PROFILE",
                subject = "UserManager",
                detail = "$profileCount active user profiles detected (Work Profile / Dual Apps / Private Space); apps inside other profiles are isolated from primary-user scans",
                severity = SurveillanceSeverity.INFO
            )
        }

        // 2. Active Device Admins
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        runCatching { dpm?.activeAdmins.orEmpty() }.getOrDefault(emptyList()).forEach { admin: ComponentName ->
            if (FamilyApps.isOurs(context, admin.packageName)) {
                val owner = runCatching { dpm?.isDeviceOwnerApp(admin.packageName) }.getOrNull() == true
                familyRights.getOrPut(admin.packageName) { mutableListOf() } += if (owner) "Device Owner (manages this phone)" else "Device admin"
                return@forEach
            }
            risks += PersistenceRiskItem(
                category = "DEVICE_ADMIN",
                subject = admin.packageName,
                detail = "Active DeviceAdmin component: ${admin.className}",
                severity = SurveillanceSeverity.WARNING
            )
        }

        familyRights.forEach { (pkg, rights) ->
            risks += PersistenceRiskItem(
                category = FAMILY_PROTECTION,
                subject = pkg,
                detail = "OmniGuard has these rights: ${rights.distinct().joinToString()}. If nobody in your family set it up, remove it.",
                severity = SurveillanceSeverity.INFO,
                appLabel = "Your family protection"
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
        val userCas = userCaCerts()
        if (userCas.isNotEmpty()) {
            risks += PersistenceRiskItem(
                category = "USER_CA_CERT",
                subject = "AndroidCAStore",
                detail = "${userCas.size} user-installed CA certificate(s) present (MITM TLS interception risk)",
                severity = SurveillanceSeverity.CRITICAL,
                fingerprint = userCas.sorted().joinToString(",")
            )
        }

        // 5b. Third-party Input Methods (Keyboards) with INTERNET permission
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        runCatching { imm?.enabledInputMethodList.orEmpty() }.getOrDefault(emptyList()).forEach { imi ->
            val pkg = imi.packageName
            val isSys = runCatching {
                (pm.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM) != 0
            }.getOrDefault(false)
            val hasNet = pm.checkPermission(Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED
            if (!isSys && hasNet) {
                val label = runCatching { imi.loadLabel(pm).toString() }.getOrDefault(pkg)
                risks += PersistenceRiskItem(
                    category = "NETWORK_IME",
                    subject = pkg,
                    detail = "Third-party keyboard ($label) has INTERNET access",
                    severity = SurveillanceSeverity.WARNING,
                    appLabel = label
                )
            }
        }

        // 5c. HTTP Proxy / JVM proxy property check
        val defaultProxy = runCatching { cm?.defaultProxy }.getOrNull()
        val sysProxyHost = System.getProperty("http.proxyHost")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("https.proxyHost")?.takeIf { it.isNotBlank() }
        val sysProxyPort = System.getProperty("http.proxyPort") ?: System.getProperty("https.proxyPort") ?: "?"
        if (defaultProxy != null && !defaultProxy.host.isNullOrBlank()) {
            risks += PersistenceRiskItem(
                category = "HTTP_PROXY",
                subject = "${defaultProxy.host}:${defaultProxy.port}",
                detail = "System HTTP proxy configured (${defaultProxy.host}:${defaultProxy.port})",
                severity = SurveillanceSeverity.WARNING
            )
        } else if (sysProxyHost != null) {
            risks += PersistenceRiskItem(
                category = "HTTP_PROXY",
                subject = "$sysProxyHost:$sysProxyPort",
                detail = "Process HTTP/HTTPS proxy property set ($sysProxyHost:$sysProxyPort)",
                severity = SurveillanceSeverity.WARNING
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
        val recentEventsByPkg = mutableListOf<Pair<String, Long>>()
        runCatching {
            val events = usm.queryEvents(nowMs - 15 * 60_000L, nowMs)
            val ev = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (!ev.packageName.isNullOrBlank()) {
                    if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                        recentForegroundPkgs += ev.packageName
                    }
                    if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ev.eventType == UsageEvents.Event.FOREGROUND_SERVICE_START)
                    ) {
                        recentEventsByPkg += ev.packageName to ev.timeStamp
                    }
                }
            }
        }

        val results = mutableListOf<CausalityBurst>()
        val windowStart = nowMs - 10 * 60_000L
        sensorEvents.take(10).forEach { se ->
            val candidatePkgs = if (se.attributedPackage != null) {
                listOf(se.attributedPackage)
            } else {
                // Shizuku-free fallback: apps waking up within ±60s of an unattributed sensor event
                recentEventsByPkg
                    .filter { (pkg, ts) -> pkg != context.packageName && kotlin.math.abs(ts - se.timestampMs) <= 60_000L }
                    .map { it.first }
                    .distinct()
                    .take(3)
            }
            candidatePkgs.forEach { pkg ->
                val uid = runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: return@forEach
                val txBytes = queryUidTxBytes(nsm, uid, se.timestampMs.coerceAtLeast(windowStart), nowMs)
                if (txBytes >= 64 * 1024L) {
                    val mode = if (se.attributedPackage != null) "attributed" else "co-occurring"
                    results += CausalityBurst(
                        packageName = pkg,
                        sensorTimestampMs = se.timestampMs,
                        postSessionTxBytes = txBytes,
                        detail = "${se.sensorType} ($mode) followed by ${txBytes / 1024} KB TX (fg=${pkg in recentForegroundPkgs})"
                    )
                }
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

    private fun userCaCerts(): List<String> = runCatching {
        KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }.aliases().toList().filter { it.startsWith("user:") }
    }.getOrDefault(emptyList())

    /** Null when Android does not let us read it. */
    fun sentBytes(context: Context, pkg: String, startMs: Long, endMs: Long): Long? {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return null
        val stats = context.getSystemService(NetworkStatsManager::class.java) ?: return null
        val uid = runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: return null
        return queryUidTxBytes(stats, uid, startMs, endMs)
    }
}

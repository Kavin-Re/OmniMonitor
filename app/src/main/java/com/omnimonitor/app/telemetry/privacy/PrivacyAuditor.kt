package com.omnimonitor.app.telemetry.privacy

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build

data class AppPrivacyReport(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val targetSdk: Int,
    val installerSource: String,
    val isDebuggable: Boolean,
    val isStopped: Boolean,
    val exportedActivities: Int,
    val exportedServices: Int,
    val exportedReceivers: Int,
    val exportedProviders: Int,
    val isolatedServiceCount: Int,
    val detectedSdkHints: List<String>,
    val dangerousPermissions: List<String>,
    val totalPermissions: Int
) {
    val totalExportedComponents: Int
        get() = exportedActivities + exportedServices + exportedReceivers + exportedProviders
}

class PrivacyAuditor(private val context: Context) {
    fun auditInstalledApps(): List<AppPrivacyReport> {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS
        val packages = runCatching { pm.getInstalledPackages(flags) }.getOrElse {
            pm.getInstalledApplications(0).mapNotNull { app ->
                runCatching { pm.getPackageInfo(app.packageName, flags) }.getOrNull()
            }
        }
        val dangerousPermCache = HashMap<String, Boolean>(128)

        return packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isDebuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val isStopped = (appInfo.flags and ApplicationInfo.FLAG_STOPPED) != 0
            val requested = pkgInfo.requestedPermissions ?: emptyArray()
            val dangerous = requested.filter { perm ->
                dangerousPermCache.getOrPut(perm) {
                    try {
                        val permInfo = pm.getPermissionInfo(perm, 0)
                        @Suppress("DEPRECATION")
                        (permInfo.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) ==
                            PermissionInfo.PROTECTION_DANGEROUS
                    } catch (_: Exception) {
                        false
                    }
                }
            }.map { it.substringAfterLast('.') }

            val installerPkg = resolveInstaller(pm, pkgInfo.packageName)
            val installerLabel = when {
                installerPkg == "com.android.vending" -> "Play Store"
                installerPkg?.contains("fdroid", ignoreCase = true) == true -> "F-Droid"
                installerPkg == "com.google.android.packageinstaller" ||
                    installerPkg == "com.android.packageinstaller" -> "Sideloaded"
                installerPkg == null && isSystem -> "Pre-installed"
                installerPkg == null -> "Unknown / ADB"
                else -> installerPkg
            }

            val componentNames = buildList {
                pkgInfo.activities?.forEach { add(it.name) }
                pkgInfo.services?.forEach { add(it.name) }
                pkgInfo.receivers?.forEach { add(it.name) }
            }
            val sdkHints = detectStaticSdkHints(componentNames)

            AppPrivacyReport(
                packageName = pkgInfo.packageName,
                appName = pm.getApplicationLabel(appInfo).toString(),
                isSystemApp = isSystem,
                targetSdk = appInfo.targetSdkVersion,
                installerSource = installerLabel,
                isDebuggable = isDebuggable,
                isStopped = isStopped,
                exportedActivities = pkgInfo.activities?.count { it.exported } ?: 0,
                exportedServices = pkgInfo.services?.count { it.exported } ?: 0,
                exportedReceivers = pkgInfo.receivers?.count { it.exported } ?: 0,
                exportedProviders = pkgInfo.providers?.count { it.exported } ?: 0,
                isolatedServiceCount = pkgInfo.services?.count { (it.flags and android.content.pm.ServiceInfo.FLAG_ISOLATED_PROCESS) != 0 } ?: 0,
                detectedSdkHints = sdkHints,
                dangerousPermissions = dangerous,
                totalPermissions = requested.size
            )
        }.sortedByDescending { it.dangerousPermissions.size * 10 + it.totalExportedComponents }
    }

    companion object {
        private val sdkPrefixes = mapOf(
            "com.google.android.gms.ads" to "Google Ads",
            "com.google.firebase.analytics" to "Firebase Analytics",
            "com.facebook.ads" to "Meta Audience",
            "com.appsflyer" to "AppsFlyer",
            "com.adjust.sdk" to "Adjust",
            "io.branch" to "Branch",
            "com.mixpanel" to "Mixpanel",
            "io.sentry" to "Sentry"
        )

        fun detectStaticSdkHints(componentClassNames: List<String>): List<String> {
            return sdkPrefixes.entries
                .filter { (prefix, _) -> componentClassNames.any { it.startsWith(prefix) } }
                .map { it.value }
        }
    }

    private fun resolveInstaller(pm: PackageManager, pkg: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.getInstallSourceInfo(pkg).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                pm.getInstallerPackageName(pkg)
            }
        } catch (_: Exception) {
            null
        }
    }
}

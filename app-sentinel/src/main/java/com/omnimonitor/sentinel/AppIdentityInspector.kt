package com.omnimonitor.sentinel

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest

data class AppIdentityRecord(
    val packageName: String,
    val appLabel: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val installerPackage: String?,
    val signingCertSha256: String?,
    val grantedSensitivePermissions: List<String>,
    val specialAccessGrants: List<String>
)

/**
 * ATIS Section 3.3 — App Identity Verification.
 * Note: A valid signature or familiar app identity is useful evidence,
 * but does not prove that an app is harmless.
 */
object AppIdentityInspector {
    private val SENSITIVE_PERMS = listOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_SMS,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_PHONE_STATE
    )

    fun inspectInstalledApps(context: Context, includeSystemApps: Boolean = false): List<AppIdentityRecord> {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES
        val packages = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())

        return packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystemApps && isSys) return@mapNotNull null

            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkgInfo.packageName)
            val versionCode = pkgInfo.longVersionCode
            val installer = resolveInstaller(pm, pkgInfo.packageName)
            val certSha = resolveSigningCertSha256(pkgInfo)
            val grantedSensitive = resolveGrantedSensitive(pkgInfo)
            val specialAccess = resolveSpecialAccess(pm, pkgInfo)

            AppIdentityRecord(
                packageName = pkgInfo.packageName,
                appLabel = label,
                versionName = pkgInfo.versionName ?: "?",
                versionCode = versionCode,
                isSystemApp = isSys,
                installerPackage = installer,
                signingCertSha256 = certSha,
                grantedSensitivePermissions = grantedSensitive,
                specialAccessGrants = specialAccess
            )
        }.sortedByDescending { it.grantedSensitivePermissions.size + it.specialAccessGrants.size }
    }

    fun humanPermissionLabel(perm: String): String = when (perm.substringAfterLast(".")) {
        "CAMERA" -> "Camera"
        "RECORD_AUDIO" -> "Microphone"
        "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION" -> "Location"
        "READ_CONTACTS" -> "Contacts"
        "READ_SMS" -> "SMS"
        "READ_CALL_LOG" -> "Call Log"
        "READ_PHONE_STATE" -> "Phone"
        else -> perm.substringAfterLast(".")
    }

    fun humanInstallerLabel(installerPackage: String?): String = when (installerPackage) {
        "com.android.vending" -> "Google Play Store"
        "com.sec.android.app.samsungapps" -> "Samsung Galaxy Store"
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller" -> "Manual APK / Browser install"
        "com.android.shell" -> "ADB / Computer install"
        "com.fdroid.fdroid", "org.fdroid.fdroid" -> "F-Droid"
        "com.amazon.venezia" -> "Amazon Appstore"
        null, "" -> "Pre-installed or unknown source"
        else -> installerPackage
    }

    fun secureFolderIsolationNote(isSamsungDevice: Boolean): String? =
        if (isSamsungDevice) {
            "Samsung Secure Folder / Work Profile apps live in a separate Android user space and are not listed here."
        } else {
            "Work Profile or Private Space apps live in a separate Android user space and are not listed here."
        }

    private fun resolveInstaller(pm: PackageManager, pkg: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = pm.getInstallSourceInfo(pkg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (info.packageSource == android.content.pm.PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE ||
                    info.packageSource == android.content.pm.PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
            ) {
                return@runCatching info.initiatingPackageName ?: "com.android.packageinstaller"
            }
            info.initiatingPackageName ?: info.installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg)
        }
    }.getOrNull()

    private fun resolveSigningCertSha256(pkgInfo: PackageInfo): String? = runCatching {
        val sig = pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull() ?: return@runCatching null
        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
        digest.joinToString(":") { "%02X".format(it) }.take(47)
    }.getOrNull()

    private fun resolveGrantedSensitive(pkgInfo: PackageInfo): List<String> {
        val req = pkgInfo.requestedPermissions ?: return emptyList()
        val flags = pkgInfo.requestedPermissionsFlags ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in req.indices) {
            val perm = req[i]
            val granted = (flags.getOrNull(i) ?: 0) and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            if (granted && perm in SENSITIVE_PERMS) {
                out += perm.substringAfterLast(".")
            }
        }
        return out
    }

    private fun resolveSpecialAccess(pm: PackageManager, pkgInfo: PackageInfo): List<String> {
        val req = pkgInfo.requestedPermissions ?: return emptyList()
        val flags = pkgInfo.requestedPermissionsFlags ?: return emptyList()
        val special = mutableListOf<String>()
        val targets = setOf(
            Manifest.permission.SYSTEM_ALERT_WINDOW to "Overlay",
            Manifest.permission.PACKAGE_USAGE_STATS to "UsageAccess",
            Manifest.permission.REQUEST_INSTALL_PACKAGES to "InstallUnknown",
            Manifest.permission.MANAGE_EXTERNAL_STORAGE to "AllFiles"
        )
        for (i in req.indices) {
            val perm = req[i]
            val granted = (flags.getOrNull(i) ?: 0) and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            val label = targets.firstOrNull { it.first == perm }?.second
            if (granted && label != null) {
                special += label
            }
        }
        return special
    }
}

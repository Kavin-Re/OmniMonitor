package com.omnimonitor.sentinel

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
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

        val componentAccess = componentAccess(context)

        return packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystemApps && isSys) return@mapNotNull null

            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkgInfo.packageName)
            val versionCode = pkgInfo.longVersionCode
            val installer = AppSource.installerOf(pm, pkgInfo.packageName)
            val certSha = resolveSigningCertSha256(pkgInfo)
            val grantedSensitive = resolveGrantedSensitive(pkgInfo)
            val specialAccess = resolveSpecialAccess(context, appInfo.uid, pkgInfo) + componentAccess.filterValues { pkgInfo.packageName in it }.keys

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
        "com.android.shell" -> "Installed via ADB"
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

    /** These are granted in Settings as app operations, so the permission flag alone does not show them. */
    private val SPECIAL_ACCESS = listOf(
        Triple(Manifest.permission.SYSTEM_ALERT_WINDOW, "android:system_alert_window", "Overlay"),
        Triple(Manifest.permission.PACKAGE_USAGE_STATS, "android:get_usage_stats", "UsageAccess"),
        Triple(Manifest.permission.REQUEST_INSTALL_PACKAGES, "android:request_install_packages", "InstallUnknown"),
        Triple(Manifest.permission.MANAGE_EXTERNAL_STORAGE, "android:manage_external_storage", "AllFiles")
    )

    private fun resolveSpecialAccess(context: Context, uid: Int, pkgInfo: PackageInfo): List<String> {
        val requested = pkgInfo.requestedPermissions.orEmpty()
        val ops = context.getSystemService(AppOpsManager::class.java)
        return SPECIAL_ACCESS.filter { (permission, op, _) ->
            val index = requested.indexOf(permission)
            if (index < 0) return@filter false
            when (runCatching { ops.unsafeCheckOpNoThrow(op, uid, pkgInfo.packageName) }.getOrDefault(AppOpsManager.MODE_DEFAULT)) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_DEFAULT ->
                    ((pkgInfo.requestedPermissionsFlags?.getOrNull(index) ?: 0) and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                else -> false
            }
        }.map { it.third }
    }

    private fun componentAccess(context: Context): Map<String, Set<String>> {
        fun packagesIn(setting: String) = Settings.Secure.getString(context.contentResolver, setting).orEmpty()
            .split(":").map { it.substringBefore("/") }.filter { it.isNotBlank() }.toSet()
        return mapOf(
            "Accessibility" to packagesIn(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            "NotificationListener" to packagesIn("enabled_notification_listeners")
        )
    }
}

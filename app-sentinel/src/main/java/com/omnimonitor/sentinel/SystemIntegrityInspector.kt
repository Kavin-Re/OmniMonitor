package com.omnimonitor.sentinel

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

data class SystemIntegritySnapshot(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val securityPatch: String,
    val buildTags: String,
    val verifiedBootState: String,
    val developerOptionsEnabled: Boolean,
    val usbDebuggingEnabled: Boolean,
    val activeAdminsCount: Int,
    val enabledA11yCount: Int,
    val isSamsungDevice: Boolean,
    val tamperSignals: List<String> = emptyList()
)

data class HardeningGuideItem(
    val id: String,
    val title: String,
    val guidance: String,
    val settingsAction: String
)

/**
 * ATIS Sections 3.7 & 9 — System Integrity Inspector & Samsung Hardening Guide.
 * Inspects accessible OS indicators and links safely to Android/Samsung Settings without silently altering anything.
 */
object SystemIntegrityInspector {
    fun inspect(context: Context, tamperSignals: List<String> = detectRuntimeTamperSignals()): SystemIntegritySnapshot {
        val devOpts = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val adb = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        val adminsCount = runCatching { dpm?.activeAdmins?.size ?: 0 }.getOrDefault(0)

        val a11y = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val a11yCount = runCatching {
            a11y?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)?.size ?: 0
        }.getOrDefault(0)

        val vbRaw = readSystemProp("ro.boot.verifiedbootstate")
        val vbState = when (vbRaw?.lowercase()) {
            "green" -> "Verified (Locked bootloader)"
            "yellow" -> "Custom key (Self-signed boot)"
            "orange" -> "Unlocked bootloader"
            "red" -> "Integrity warning"
            else -> "Hidden by Android (Normal on non-rooted phones)"
        }
        val mfg = Build.MANUFACTURER ?: "Unknown"

        return SystemIntegritySnapshot(
            manufacturer = mfg,
            model = Build.MODEL ?: "Unknown",
            androidVersion = "Android ${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})",
            securityPatch = Build.VERSION.SECURITY_PATCH ?: "Unknown",
            buildTags = Build.TAGS ?: "Unknown",
            verifiedBootState = vbState,
            developerOptionsEnabled = devOpts,
            usbDebuggingEnabled = adb,
            activeAdminsCount = adminsCount,
            enabledA11yCount = a11yCount,
            isSamsungDevice = mfg.equals("samsung", ignoreCase = true),
            tamperSignals = tamperSignals
        )
    }

    fun detectRuntimeTamperSignals(): List<String> {
        val signals = mutableListOf<String>()
        if (Build.TAGS?.contains("test-keys", ignoreCase = true) == true) {
            signals += "OS build signed with test-keys"
        }
        val rootPaths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/data/adb/magisk", "/data/adb/ksu", "/data/adb/ap"
        )
        rootPaths.firstOrNull { path -> runCatching { java.io.File(path).exists() }.getOrDefault(false) }?.let { hit ->
            signals += "Root binary/artifact found ($hit)"
        }
        val mapsText = runCatching {
            java.io.File("/proc/self/maps").bufferedReader().use { reader ->
                reader.lineSequence().take(400).joinToString("\n")
            }
        }.getOrDefault("")
        listOf("frida", "lsposed", "edxposed", "xposed", "riru", "zygisk").forEach { marker ->
            if (mapsText.contains(marker, ignoreCase = true)) {
                signals += "Hook/instrumentation library in memory ($marker)"
            }
        }
        val fridaPortOpen = runCatching {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", 27042), 120)
                true
            }
        }.getOrDefault(false)
        if (fridaPortOpen) {
            signals += "Frida instrumentation port 27042 open on localhost"
        }
        return signals
    }

    fun buildHardeningChecklist(snapshot: SystemIntegritySnapshot): List<HardeningGuideItem> {
        val list = mutableListOf<HardeningGuideItem>()
        if (snapshot.isSamsungDevice) {
            list += HardeningGuideItem(
                id = "auto_blocker",
                title = "Samsung Auto Blocker",
                guidance = "Blocks unknown APK installs and USB commands. Note: 'Maximum restrictions' also disables 2G networks and blocks shared albums/links in Samsung apps — review before turning on Maximum.",
                settingsAction = Settings.ACTION_SECURITY_SETTINGS
            )
        }
        list += HardeningGuideItem(
            id = "perm_review",
            title = "Review Camera, Mic & Location Permissions",
            guidance = "Audit which apps hold Camera, Microphone, Location, Contacts, SMS, and Nearby Devices.",
            settingsAction = Settings.ACTION_PRIVACY_SETTINGS
        )
        list += HardeningGuideItem(
            id = "a11y_admin",
            title = "Audit Accessibility (${snapshot.enabledA11yCount}) & Device Admins (${snapshot.activeAdminsCount})",
            guidance = "Disable any Accessibility service or Device Administrator you do not actively recognize.",
            settingsAction = Settings.ACTION_ACCESSIBILITY_SETTINGS
        )
        if (snapshot.usbDebuggingEnabled) {
            list += HardeningGuideItem(
                id = "adb_off",
                title = "USB Debugging Is Enabled",
                guidance = "Disable USB debugging in Developer options when not actively developing.",
                settingsAction = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            )
        }
        list += HardeningGuideItem(
            id = "lockscreen_notifs",
            title = "Lock-Screen Notification Privacy & Strong PIN",
            guidance = "Hide sensitive notification content on the lock screen and use a strong PIN/password.",
            settingsAction = Settings.ACTION_SECURITY_SETTINGS
        )
        return list
    }

    fun openSettingsSafely(context: Context, action: String) {
        runCatching {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun readSystemProp(prop: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        (get.invoke(null, prop) as? String)?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

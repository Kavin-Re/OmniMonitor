package com.omnimonitor.app.core.resilience

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

data class OemGuidance(
    val manufacturer: String,
    val apiLevel: Int,
    val quirkSummary: String,
    val recommendedAction: String,
    val needsAutostartSetting: Boolean,
    val supportsRestrictedSettingsRescue: Boolean
)

object OemCompatibilityRegistry {
    fun evaluate(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        apiLevel: Int = Build.VERSION.SDK_INT
    ): OemGuidance {
        val m = manufacturer.trim().lowercase()
        val restrictedRescue = apiLevel >= 33 // Android 13+ Restricted Settings gate
        return when {
            "xiaomi" in m || "redmi" in m || "poco" in m -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "Xiaomi" },
                apiLevel = apiLevel,
                quirkSummary = "MIUI/HyperOS may kill background services and block background pop-ups.",
                recommendedAction = "Enable Autostart, set Battery Saver to No Restrictions, and allow Display pop-up windows while running in background.",
                needsAutostartSetting = true,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
            "samsung" in m -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "Samsung" },
                apiLevel = apiLevel,
                quirkSummary = "One UI Sleeping/Deep Sleeping Apps can pause UsageStats & Accessibility watchers.",
                recommendedAction = "Add this app to Never Sleeping Apps and set Battery to Unrestricted.",
                needsAutostartSetting = false,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
            "oneplus" in m || "oppo" in m || "realme" in m -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "ColorOS/OxygenOS" },
                apiLevel = apiLevel,
                quirkSummary = "ColorOS/OxygenOS aggressively freezes background accessibility services.",
                recommendedAction = "Enable Allow background activity & Auto-launch in App Info → Battery usage.",
                needsAutostartSetting = true,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
            "vivo" in m || "iqoo" in m -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "Vivo" },
                apiLevel = apiLevel,
                quirkSummary = "FuntouchOS/OriginOS restricts background power consumption.",
                recommendedAction = "Enable High background power consumption & Autostart.",
                needsAutostartSetting = true,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
            "motorola" in m -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "Motorola" },
                apiLevel = apiLevel,
                quirkSummary = "Near-stock Android with Moto Adaptive Battery throttling.",
                recommendedAction = "Set app Battery usage to Unrestricted for reliable lockout checks.",
                needsAutostartSetting = false,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
            else -> OemGuidance(
                manufacturer = manufacturer.ifBlank { "Android" },
                apiLevel = apiLevel,
                quirkSummary = if (apiLevel >= 35) "Android 15+ enforces strict foreground service & restricted settings rules." else "Standard Android Doze/App Standby applies.",
                recommendedAction = "Set Battery usage to Unrestricted.",
                needsAutostartSetting = false,
                supportsRestrictedSettingsRescue = restrictedRescue
            )
        }
    }

    fun openOemAutostartOrBatterySettings(context: Context): Boolean {
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault("OmniGuard")
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                .putExtra("package_name", context.packageName)
                .putExtra("package_label", appLabel),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity")),
            // "Never sleeping apps" on One UI, then its battery page.
            Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY").setPackage("com.samsung.android.lool")
                .putExtra("activity_type", 2),
            Intent().setComponent(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")),
            Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching {
                // Throws when this maker has no such page. Asking first needs a visibility entry for each of them.
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}

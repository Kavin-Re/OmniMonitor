package com.omnimonitor.app.telemetry.hardware

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.view.Display

data class HardwareSnapshot(
    val model: String = "${Build.MANUFACTURER ?: "Android"} ${Build.MODEL ?: "Device"}",
    val socInfo: String = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE) ?: "Unknown",
    val abis: String = Build.SUPPORTED_ABIS?.joinToString(", ") ?: "Unknown",
    val androidVersion: String = "Android ${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})",
    val securityPatch: String = Build.VERSION.SECURITY_PATCH ?: "Unknown",
    val kernelVersion: String = System.getProperty("os.version") ?: "Unknown",
    val thermalStatus: String = "Unknown",
    val displaySummary: String = "Unknown",
    val hasNfc: Boolean = false,
    val hasUwb: Boolean = false,
    val hasBle: Boolean = false
)

class HardwareTelemetry(private val context: Context) {
    fun collect(): HardwareSnapshot {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermal = when (pm?.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "Nominal (None)"
            PowerManager.THERMAL_STATUS_LIGHT -> "Light"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
            else -> "Unknown"
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val mode = display?.let { runCatching { it.mode }.getOrNull() }
        val displayText = if (mode != null) {
            "${mode.physicalWidth}×${mode.physicalHeight} @ ${mode.refreshRate.toInt()} Hz"
        } else {
            "Unavailable"
        }

        val pkgMgr = context.packageManager
        return HardwareSnapshot(
            thermalStatus = thermal,
            displaySummary = displayText,
            hasNfc = pkgMgr.hasSystemFeature(PackageManager.FEATURE_NFC),
            hasUwb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                pkgMgr.hasSystemFeature("android.hardware.uwb")
            } else false,
            hasBle = pkgMgr.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        )
    }
}

package com.omnimonitor.app.telemetry.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import kotlin.math.abs

data class BatterySnapshot(
    val levelPercent: Int = 0,
    val temperatureCelsius: Float = 0f,
    val voltageMv: Int = 0,
    val currentMicroAmps: Int? = null,
    val powerWatts: Float = 0f,
    val chargerQuality: String = "N/A",
    val thermalStatus: String = "Nominal",
    val statusLabel: String = "Unknown",
    val healthLabel: String = "Unknown",
    val technology: String = "Unknown",
    val cycleCount: Int? = null,
    val thermalHeadroom: Float? = null,
    val isPlugged: Boolean = false
)

class BatteryTelemetry(private val context: Context) {
    fun sample(): BatterySnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) (level * 100) / scale else 0

        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val rawCurrent = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val tech = intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "Unknown"

        val status = when (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not Charging"
            else -> "Unknown"
        }

        // Calibrate sign: some OEMs (e.g. Motorola Moto G34) report negative uA while charging.
        val currentNow: Int? = if (rawCurrent == Int.MIN_VALUE) {
            null
        } else if (status == "Charging" && rawCurrent < 0) {
            -rawCurrent
        } else if (status == "Discharging" && rawCurrent > 0) {
            -rawCurrent
        } else {
            rawCurrent
        }

        val health = when (intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "Unknown"
        }

        // P(W) = V(mV) * I(uA) / 10^9
        val watts = if (currentNow != null && voltage > 0) {
            (voltage.toDouble() * currentNow.toDouble() / 1_000_000_000.0).toFloat()
        } else 0f

        val absWatts = abs(watts)
        val chargerQuality = when {
            status != "Charging" -> "Not charging"
            absWatts < 0.1f -> "Unknown"
            absWatts < 5.0f -> "Slow USB (<5W)"
            absWatts <= 12.0f -> "Standard (5–12W)"
            else -> "Fast / PD (>12W)"
        }

        val thermal = when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "Nominal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Light"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
            else -> "Elevated"
        }

        val cycleCount = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            intent?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)?.takeIf { it >= 0 }
        } else null

        val headroom = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching { pm.getThermalHeadroom(30).takeIf { !it.isNaN() && it >= 0f } }.getOrNull()
        } else null

        return BatterySnapshot(
            levelPercent = percent,
            temperatureCelsius = tempTenths / 10f,
            voltageMv = voltage,
            currentMicroAmps = currentNow,
            powerWatts = watts,
            chargerQuality = chargerQuality,
            thermalStatus = thermal,
            statusLabel = status,
            healthLabel = health,
            technology = tech,
            cycleCount = cycleCount,
            thermalHeadroom = headroom,
            isPlugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        )
    }
}

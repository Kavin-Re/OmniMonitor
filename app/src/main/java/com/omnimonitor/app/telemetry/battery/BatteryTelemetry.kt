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

/** Brings the reading of the battery chip to microamperes, positive while charging. */
internal object BatteryCurrent {
    /** 20 A if it were milliamperes, which no phone charges with. */
    private const val SURELY_MICRO = 20_000

    fun provesMicroAmps(raw: Int): Boolean = raw != Int.MIN_VALUE && abs(raw) >= SURELY_MICRO

    /**
     * Android asks for microamperes, but the firmware of some phones answers in milliamperes. A phone that is awake
     * draws far more than 20 mA, so smaller numbers are milliamperes unless this phone proved otherwise before.
     * Next to a full battery the current can really be that small, so there the number is left alone.
     */
    fun microAmps(raw: Int, status: String, provenMicro: Boolean): Int? {
        if (raw == Int.MIN_VALUE) return null
        val flowing = status == "Charging" || status == "Discharging"
        val micro = if (flowing && !provenMicro && !provesMicroAmps(raw)) raw * 1_000 else raw
        // Some phones (e.g. Motorola Moto G34) report a negative current while charging.
        return when (status) {
            "Charging" -> abs(micro)
            "Discharging" -> -abs(micro)
            else -> micro
        }
    }
}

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

        val prefs = context.getSharedPreferences("battery_current_unit", Context.MODE_PRIVATE)
        val provenMicro = prefs.getBoolean("micro_amps", false) || BatteryCurrent.provesMicroAmps(rawCurrent)
        if (provenMicro && !prefs.contains("micro_amps")) prefs.edit().putBoolean("micro_amps", true).apply()
        val currentNow = BatteryCurrent.microAmps(rawCurrent, status, provenMicro)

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

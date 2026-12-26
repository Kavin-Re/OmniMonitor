package com.omnimonitor.app.telemetry.battery

data class PowerSample(
    val elapsedMs: Long,
    val voltageMv: Int,
    val currentUa: Long,
    val levelPercent: Int,
    val tempDeciC: Int
)

enum class ChargePhase {
    CONSTANT_CURRENT,
    CV_TAPER,
    THERMAL_THROTTLE,
    HOLD_FULL,
    DISCHARGING
}

data class DrainAttributionResult(
    val appSharesPercent: Map<String, Double>,
    val unattributedPercent: Double,
    val confidenceGrade: String
)

object BatteryAndThermalDepth {
    /**
     * Trapezoidal energy integration in mWh over elapsedRealtimeMs.
     * P(mW) = (V_mV * I_uA) / 1_000_000.0
     */
    fun integrateEnergyMwh(samples: List<PowerSample>): Double {
        if (samples.size < 2) return 0.0
        val sorted = samples.sortedBy { it.elapsedMs }
        var totalMwh = 0.0
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val curr = sorted[i]
            val dtHours = (curr.elapsedMs - prev.elapsedMs).coerceAtLeast(0L) / 3_600_000.0
            val i1 = if (prev.currentUa == Int.MIN_VALUE.toLong() || prev.currentUa == Long.MIN_VALUE) 0L else kotlin.math.abs(prev.currentUa)
            val i2 = if (curr.currentUa == Int.MIN_VALUE.toLong() || curr.currentUa == Long.MIN_VALUE) 0L else kotlin.math.abs(curr.currentUa)
            val p1Mw = (prev.voltageMv * i1) / 1_000_000.0
            val p2Mw = (curr.voltageMv * i2) / 1_000_000.0
            totalMwh += ((p1Mw + p2Mw) * 0.5) * dtHours
        }
        return totalMwh
    }

    fun classifyChargePhase(sample: PowerSample, isPlugged: Boolean): ChargePhase {
        if (!isPlugged) return ChargePhase.DISCHARGING
        if (sample.levelPercent >= 99 && kotlin.math.abs(sample.currentUa) < 150_000L) {
            return ChargePhase.HOLD_FULL
        }
        if (sample.tempDeciC >= 410) {
            return ChargePhase.THERMAL_THROTTLE
        }
        if (sample.levelPercent >= 80 && sample.currentUa != Int.MIN_VALUE.toLong() && sample.currentUa != Long.MIN_VALUE && kotlin.math.abs(sample.currentUa) < 1_000_000L) {
            return ChargePhase.CV_TAPER
        }
        return ChargePhase.CONSTANT_CURRENT
    }

    fun attributeDrainWithUnattributed(
        appWeights: Map<String, Double>,
        totalObservedDrainPercent: Double
    ): DrainAttributionResult {
        if (totalObservedDrainPercent <= 0.0 || appWeights.isEmpty()) {
            return DrainAttributionResult(emptyMap(), 100.0, "LOW")
        }
        val weightSum = appWeights.values.sum().coerceAtLeast(0.0)
        // Cap attributed foreground/network model at 85% so background/OS idle stays honestly unattributed
        val attributedTotal = minOf(85.0, if (weightSum > 0.0) 80.0 else 0.0)
        val shares = if (weightSum > 0.0) {
            appWeights.mapValues { (_, w) -> (w / weightSum) * attributedTotal }
        } else emptyMap()
        val unattributed = (100.0 - shares.values.sum()).coerceIn(0.0, 100.0)
        val grade = if (shares.isNotEmpty() && totalObservedDrainPercent >= 5.0) "MEDIUM" else "LOW"
        return DrainAttributionResult(shares, unattributed, grade)
    }

    fun thermalSlopeDegCPerMin(older: PowerSample, newer: PowerSample): Double {
        val dtMin = (newer.elapsedMs - older.elapsedMs) / 60_000.0
        if (dtMin <= 0.0) return 0.0
        return ((newer.tempDeciC - older.tempDeciC) / 10.0) / dtMin
    }
}

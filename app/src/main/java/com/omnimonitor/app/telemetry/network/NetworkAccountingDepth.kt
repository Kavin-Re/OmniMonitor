package com.omnimonitor.app.telemetry.network

import kotlin.math.roundToInt

data class BurnRateConfidenceInterval(
    val avgMbPerDay: Double,
    val minDaysRemaining: Double,
    val medianDaysRemaining: Double,
    val maxDaysRemaining: Double
)

data class CellularBandInfo(
    val bandName: String,
    val approxFreqMhz: Int
)

enum class CellularAnomalyState {
    NORMAL,
    PENDING_DEBOUNCE,
    SUSTAINED_2G_ANOMALY
}

object NetworkAccountingDepth {
    fun reconcileFgBgTotal(fgBytes: Long, bgBytes: Long, totalBytes: Long): Boolean {
        val sum = fgBytes + bgBytes
        val tolerance = maxOf(1024L, (totalBytes * 0.02).toLong())
        return kotlin.math.abs(sum - totalBytes) <= tolerance
    }

    fun computeBurnRateConfidence(dailyUsageMb: List<Double>, remainingQuotaMb: Double): BurnRateConfidenceInterval {
        if (dailyUsageMb.isEmpty() || remainingQuotaMb <= 0.0) {
            return BurnRateConfidenceInterval(0.0, 0.0, 0.0, 0.0)
        }
        val sorted = dailyUsageMb.sorted()
        val avg = sorted.average().coerceAtLeast(0.1)
        val p25 = sorted[(sorted.size * 0.25).toInt().coerceIn(0, sorted.lastIndex)].coerceAtLeast(0.1)
        val p50 = sorted[(sorted.size * 0.50).toInt().coerceIn(0, sorted.lastIndex)].coerceAtLeast(0.1)
        val p75 = sorted[(sorted.size * 0.75).toInt().coerceIn(0, sorted.lastIndex)].coerceAtLeast(0.1)
        return BurnRateConfidenceInterval(
            avgMbPerDay = avg,
            minDaysRemaining = remainingQuotaMb / p75,
            medianDaysRemaining = remainingQuotaMb / p50,
            maxDaysRemaining = remainingQuotaMb / p25
        )
    }

    fun earfcnToBand(earfcn: Int): CellularBandInfo = when (earfcn) {
        in 0..599 -> CellularBandInfo("LTE B1", 2100)
        in 1200..1949 -> CellularBandInfo("LTE B3", 1800)
        in 2400..2649 -> CellularBandInfo("LTE B5", 850)
        in 2750..3449 -> CellularBandInfo("LTE B7", 2600)
        in 3450..3799 -> CellularBandInfo("LTE B8", 900)
        in 9210..9659 -> CellularBandInfo("LTE B28", 700)
        in 38650..39649 -> CellularBandInfo("LTE B40", 2300)
        in 39650..41589 -> CellularBandInfo("LTE B41", 2500)
        else -> CellularBandInfo("LTE EARFCN $earfcn", 0)
    }

    /**
     * Downlink ranges of 3GPP TS 38.104, table 5.4.2.3-1. Bands overlap, so the number alone gives the usual name:
     * n78 is a part of n77, and n7 and n38 lie inside n41.
     */
    fun nrArfcnToBand(nrArfcn: Int): CellularBandInfo {
        val name = when (nrArfcn) {
            in 422000..434000 -> "NR n1"
            in 361000..376000 -> "NR n3"
            in 151600..160600 -> "NR n28"
            in 499200..537999 -> "NR n41"
            in 620000..653333 -> "NR n78"
            in 653334..680000 -> "NR n77"
            else -> "NR ARFCN $nrArfcn"
        }
        return CellularBandInfo(name, nrArfcnToMhz(nrArfcn)?.roundToInt() ?: 0)
    }

    /** 3GPP TS 38.104, table 5.4.2.1-1: the steps get wider at 3 GHz and at 24.25 GHz. Null outside the table. */
    fun nrArfcnToMhz(nrArfcn: Int): Double? = when (nrArfcn) {
        in 0..599_999 -> nrArfcn * 0.005
        in 600_000..2_016_666 -> 3_000.0 + (nrArfcn - 600_000) * 0.015
        in 2_016_667..3_279_165 -> 24_250.08 + (nrArfcn - 2_016_667) * 0.060
        else -> null
    }

    /**
     * Debounces 4G/5G -> 2G drops over ~30s hysteresis while ignoring airplane mode.
     * Labeled as "SUSTAINED_2G_ANOMALY", never "IMSI catcher".
     */
    fun evaluate2gAnomaly(
        is2gNow: Boolean,
        airplaneModeOn: Boolean,
        dropStartedElapsedMs: Long?,
        nowElapsedMs: Long,
        debounceMs: Long = 30_000L
    ): CellularAnomalyState {
        if (airplaneModeOn || !is2gNow) return CellularAnomalyState.NORMAL
        val start = dropStartedElapsedMs ?: return CellularAnomalyState.PENDING_DEBOUNCE
        return if (nowElapsedMs - start >= debounceMs) {
            CellularAnomalyState.SUSTAINED_2G_ANOMALY
        } else {
            CellularAnomalyState.PENDING_DEBOUNCE
        }
    }
}

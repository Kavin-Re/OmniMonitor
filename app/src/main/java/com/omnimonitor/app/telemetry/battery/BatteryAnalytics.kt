package com.omnimonitor.app.telemetry.battery

import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import java.util.Locale
import kotlin.math.abs

data class BatteryAnalyticsSnapshot(
    val ratePercentPerHour: Float? = null,
    val etaSummary: String = "Collecting samples...",
    val dischargeWindowSummary: String = "No recent discharge window",
    val sampleCount: Int = 0
)

object BatteryAnalytics {
    fun compute(samplesDesc: List<BatterySampleEntity>, currentLevel: Int, isCharging: Boolean): BatteryAnalyticsSnapshot {
        if (samplesDesc.size < 2) {
            return BatteryAnalyticsSnapshot(
                sampleCount = samplesDesc.size,
                etaSummary = "Need more samples (30s+)"
            )
        }
        val newest = samplesDesc.first()
        val oldest = samplesDesc.last()
        val dtHours = (newest.timestampUtc - oldest.timestampUtc) / 3_600_000.0
        if (dtHours < 0.01) {
            return BatteryAnalyticsSnapshot(sampleCount = samplesDesc.size, etaSummary = "Warming up...")
        }

        val safeLevel = currentLevel.coerceIn(0, 100)
        val dLevel = newest.levelPercent - oldest.levelPercent
        val ratePerHr = (dLevel / dtHours).toFloat()
        val etaText = when {
            isCharging && ratePerHr > 0.5f -> {
                val hoursLeft = (100 - safeLevel) / ratePerHr
                String.format(Locale.US, "~%.1fh to 100%%", hoursLeft)
            }
            !isCharging && ratePerHr < -0.5f -> {
                val hoursLeft = safeLevel / abs(ratePerHr)
                String.format(Locale.US, "~%.1fh remaining", hoursLeft)
            }
            else -> "Stable (<0.5%/hr)"
        }

        val dischargingSamples = samplesDesc.filter { !it.isCharging }
        val dischargeSummary = if (dischargingSamples.size >= 2) {
            val dNewest = dischargingSamples.first()
            val dOldest = dischargingSamples.last()
            val dDt = (dNewest.timestampUtc - dOldest.timestampUtc) / 3_600_000.0
            if (dDt >= 0.05) {
                val dRate = (dNewest.levelPercent - dOldest.levelPercent) / dDt
                String.format(Locale.US, "%.1f %%/hr across %d samples", dRate, dischargingSamples.size)
            } else {
                "Collecting discharge window..."
            }
        } else {
            "No recent discharge window"
        }

        return BatteryAnalyticsSnapshot(
            ratePercentPerHour = ratePerHr,
            etaSummary = etaText,
            dischargeWindowSummary = dischargeSummary,
            sampleCount = samplesDesc.size
        )
    }
}

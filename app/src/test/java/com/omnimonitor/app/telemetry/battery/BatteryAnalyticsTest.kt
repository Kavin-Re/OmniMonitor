package com.omnimonitor.app.telemetry.battery

import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryAnalyticsTest {
    private fun sample(ts: Long, level: Int, charging: Boolean) = BatterySampleEntity(
        timestampUtc = ts,
        elapsedRealtimeMs = ts,
        bootId = "boot-1",
        levelPercent = level,
        temperatureC = 34.0f,
        voltageMv = 4000,
        currentMicroAmps = 500_000,
        powerWatts = 2.0f,
        isCharging = charging,
        statusLabel = if (charging) "Charging" else "Discharging"
    )

    @Test
    fun compute_requiresAtLeastTwoSamples() {
        val result = BatteryAnalytics.compute(listOf(sample(1000L, 50, true)), 50, true)
        assertNull(result.ratePercentPerHour)
    }

    @Test
    fun compute_calculatesChargingRateAndEta() {
        val newest = sample(3_600_000L, 60, true)
        val oldest = sample(0L, 40, true)
        val result = BatteryAnalytics.compute(listOf(newest, oldest), 60, true)
        assertNotNull(result.ratePercentPerHour)
        assertTrue(result.ratePercentPerHour!! > 19.0f)
        assertTrue(result.etaSummary.contains("to 100%"))
    }

    @Test
    fun compute_calculatesDischargingRateAndEta() {
        val newest = sample(3_600_000L, 70, false)
        val oldest = sample(0L, 80, false)
        val result = BatteryAnalytics.compute(listOf(newest, oldest), 70, false)
        assertNotNull(result.ratePercentPerHour)
        assertTrue(result.ratePercentPerHour!! < -9.0f)
        assertTrue(result.etaSummary.contains("remaining"))
    }
}

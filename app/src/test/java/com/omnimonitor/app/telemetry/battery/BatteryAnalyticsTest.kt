package com.omnimonitor.app.telemetry.battery

import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryAnalyticsTest {
    @Test
    fun compute_clampsOutOfRangeLevelAndFormatsEta() {
        val samplesDesc = listOf(
            BatterySampleEntity(
                timestampUtc = 7_200_000L,
                elapsedRealtimeMs = 7_200_000L,
                bootId = "b1",
                levelPercent = 60,
                temperatureC = 30f,
                voltageMv = 3900,
                currentMicroAmps = -200_000,
                powerWatts = 0.78f,
                isCharging = false,
                statusLabel = "Discharging"
            ),
            BatterySampleEntity(
                timestampUtc = 3_600_000L,
                elapsedRealtimeMs = 3_600_000L,
                bootId = "b1",
                levelPercent = 70,
                temperatureC = 30f,
                voltageMv = 4000,
                currentMicroAmps = -200_000,
                powerWatts = 0.80f,
                isCharging = false,
                statusLabel = "Discharging"
            )
        )
        val snap = BatteryAnalytics.compute(samplesDesc, currentLevel = -5, isCharging = false)
        assertFalse(snap.etaSummary.contains("-"))
        assertTrue(snap.etaSummary.contains("0.0h"))
    }
}

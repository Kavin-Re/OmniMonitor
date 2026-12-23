package com.omnimonitor.app.core.intelligence

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.storage.StorageSnapshot
import org.junit.Assert.assertTrue
import org.junit.Test

class IntelligenceEngineTest {
    @Test
    fun evaluate_flagsThermalAndStorageAndProducesScore() {
        val state = OmniUiState(
            battery = BatterySnapshot(levelPercent = 85, temperatureCelsius = 42.0f, statusLabel = "Charging"),
            storage = StorageSnapshot(totalBytes = 100_000_000_000L, freeBytes = 2_000_000_000L)
        )
        val report = IntelligenceEngine.evaluate(state, nowUtc = 1000L, bootId = "boot-test")
        assertTrue(report.healthScore < 100)
        assertTrue(report.insights.any { it.ruleId == "#101" })
        assertTrue(report.insights.any { it.ruleId == "#106" })
        assertTrue(report.insights.any { it.ruleId == "#113" })
    }
}

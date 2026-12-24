package com.omnimonitor.app.core.diagnostics

import com.omnimonitor.app.feature.lockout.TotpEngine
import com.omnimonitor.app.telemetry.network.CellularAnomalyState
import com.omnimonitor.app.telemetry.network.NetworkAccountingDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPass8Test {
    @Test
    fun goldenTraceReplay_2gAnomalyAndTotpGuardsAchieveFullPrecisionRecall() {
        val seed = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val steps = listOf(
            GoldenTraceStep(
                label = "2g_airplane_ignored",
                expectedPositive = false,
                predictedPositive = NetworkAccountingDepth.evaluate2gAnomaly(true, true, 0L, 45_000L) == CellularAnomalyState.SUSTAINED_2G_ANOMALY
            ),
            GoldenTraceStep(
                label = "2g_sustained_40s",
                expectedPositive = true,
                predictedPositive = NetworkAccountingDepth.evaluate2gAnomaly(true, false, 0L, 40_000L) == CellularAnomalyState.SUSTAINED_2G_ANOMALY
            ),
            GoldenTraceStep(
                label = "totp_fuzz_empty_rejected",
                expectedPositive = false,
                predictedPositive = TotpEngine.verifyWithGuards(seed, "", 1_234_567_890_000L, -1L, 0, 0L) is com.omnimonitor.app.feature.lockout.TotpVerifyResult.Accepted
            )
        )
        val metrics = GoldenTraceReplay.evaluate(steps)
        assertEquals(1.0, metrics.precision, 0.001)
        assertEquals(1.0, metrics.recall, 0.001)
        assertTrue(metrics.falsePositives == 0)
    }
}

package com.omnimonitor.app.telemetry.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPass1Test {
    @Test
    fun burnRateConfidence_earfcn_and2gAnomalyDebounceWork() {
        assertTrue(NetworkAccountingDepth.reconcileFgBgTotal(600_000L, 400_000L, 1_000_000L))
        val ci = NetworkAccountingDepth.computeBurnRateConfidence(listOf(100.0, 200.0, 300.0, 400.0), 1000.0)
        assertTrue(ci.minDaysRemaining <= ci.medianDaysRemaining && ci.medianDaysRemaining <= ci.maxDaysRemaining)

        assertEquals("LTE B3", NetworkAccountingDepth.earfcnToBand(1500).bandName)
        assertEquals("NR n78", NetworkAccountingDepth.nrArfcnToBand(632628).bandName)

        assertEquals(
            CellularAnomalyState.NORMAL,
            NetworkAccountingDepth.evaluate2gAnomaly(is2gNow = true, airplaneModeOn = true, dropStartedElapsedMs = 0L, nowElapsedMs = 40_000L)
        )
        assertEquals(
            CellularAnomalyState.PENDING_DEBOUNCE,
            NetworkAccountingDepth.evaluate2gAnomaly(is2gNow = true, airplaneModeOn = false, dropStartedElapsedMs = 10_000L, nowElapsedMs = 25_000L)
        )
        assertEquals(
            CellularAnomalyState.SUSTAINED_2G_ANOMALY,
            NetworkAccountingDepth.evaluate2gAnomaly(is2gNow = true, airplaneModeOn = false, dropStartedElapsedMs = 10_000L, nowElapsedMs = 45_000L)
        )
    }
}

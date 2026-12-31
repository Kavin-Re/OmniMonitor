package com.omnimonitor.app.telemetry.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPass1Test {
    @Test
    fun nrFrequencyFollowsTheThreeRangesOfTheStandard() {
        fun mhz(n: Int) = NetworkAccountingDepth.nrArfcnToMhz(n)!!
        assertEquals(2_999.995, mhz(599_999), 1e-6)
        assertEquals(3_000.0, mhz(600_000), 1e-6)
        assertEquals(3_300.0, mhz(620_000), 1e-6)
        assertEquals(24_249.99, mhz(2_016_666), 1e-6)
        assertEquals(24_250.08, mhz(2_016_667), 1e-6)
        assertEquals(99_999.96, mhz(3_279_165), 1e-6)
        assertEquals(null, NetworkAccountingDepth.nrArfcnToMhz(3_279_166))

        assertEquals(CellularBandInfo("NR n41", 2_593), NetworkAccountingDepth.nrArfcnToBand(518_598))
        assertEquals(CellularBandInfo("NR n78", 3_489), NetworkAccountingDepth.nrArfcnToBand(632_628))
        assertEquals(CellularBandInfo("NR n77", 3_900), NetworkAccountingDepth.nrArfcnToBand(660_000))
        assertEquals(CellularBandInfo("NR ARFCN 700000", 4_500), NetworkAccountingDepth.nrArfcnToBand(700_000))
        assertEquals(28_000, NetworkAccountingDepth.nrArfcnToBand(2_079_166).approxFreqMhz)
    }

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

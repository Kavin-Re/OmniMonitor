package com.omnimonitor.app.feature.dataplan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class DataPlanBurnRateTest {
    @Test
    fun compute_calculatesBurnRateAndDaysRemaining() {
        val twoGb = 2L * 1024L * 1024L * 1024L // 2048 MB
        val forecast = DataPlanBurnRate.compute(twoGb, quotaMb = 10_240L)
        assertEquals(2048f, forecast.burnRateMbPerDay, 1f)
        assertNotNull(forecast.daysRemainingAtRate)
        assertEquals(5, forecast.daysRemainingAtRate)
    }
}

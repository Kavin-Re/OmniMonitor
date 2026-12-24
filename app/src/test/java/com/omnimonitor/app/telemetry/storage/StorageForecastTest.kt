package com.omnimonitor.app.telemetry.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class StorageForecastTest {
    @Test
    fun compute_estimatesDaysToFull() {
        val tenGb = 10L * 1024L * 1024L * 1024L
        val forecast = StorageForecast.compute(tenGb, 512f)
        assertNotNull(forecast.estimatedDaysToFull)
        assertEquals(20, forecast.estimatedDaysToFull)
    }
}

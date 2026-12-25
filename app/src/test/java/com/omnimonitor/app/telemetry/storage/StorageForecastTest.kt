package com.omnimonitor.app.telemetry.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StorageForecastTest {
    @Test
    fun compute_estimatesDaysToFull() {
        val tenGb = 10L * 1024L * 1024L * 1024L
        val forecast = StorageForecast.compute(tenGb, 512f)
        assertNotNull(forecast.estimatedDaysToFull)
        assertEquals(20, forecast.estimatedDaysToFull)
    }

    @Test
    fun compute_rejectsNonFiniteGrowthAndNegativeFreeBytes() {
        val infForecast = StorageForecast.compute(-100L, Float.POSITIVE_INFINITY)
        assertEquals(0L, infForecast.freeBytes)
        assertEquals(0f, infForecast.growthMbPerDay, 0.001f)
        assertNull(infForecast.estimatedDaysToFull)

        val nanForecast = StorageForecast.compute(1024L * 1024L, Float.NaN)
        assertNull(nanForecast.estimatedDaysToFull)
    }
}

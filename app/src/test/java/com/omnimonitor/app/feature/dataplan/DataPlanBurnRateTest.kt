package com.omnimonitor.app.feature.dataplan

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import com.omnimonitor.app.core.monitoring.FailureCode
import com.omnimonitor.app.core.monitoring.FailureDetection
import com.omnimonitor.app.core.monitoring.PlanUsage
import com.omnimonitor.app.telemetry.storage.StorageSnapshot
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataPlanBurnRateTest {
    private val mb = 1024L * 1024L
    private val june = LocalDate.of(2027, 6, 5)
    private fun forecast(days: List<Long>, todayMb: Long = 0, quotaMb: Long = 10_000) = DataPlanBurnRate.forecast(
        DailyMobileUse(june, days.map { it * mb }), PlanUsage(june, (days.sum() + todayMb) * mb, null), quotaMb
    )

    @Test
    fun oneFilmDoesNotRaiseTheForecast() {
        // Ten days of about 100 MB and one of 4 GB. Today is day 11 of 30.
        val f = forecast(listOf(100, 90, 110, 100, 4_000, 100, 95, 105, 100, 100), todayMb = 40)!!
        assertEquals(100 * mb, f.medianBytesPerDay)
        assertEquals(19, f.daysLeft)
        assertEquals((4_900 + 100 + 19 * 100L) * mb, f.expectedBytes)
        assertTrue(f.lowBytes <= f.expectedBytes && f.expectedBytes < f.highBytes)
        assertTrue("a range, not the film", f.highBytes < 7_100 * mb)
        assertNull(f.daysUntilEmpty)
    }

    @Test
    fun aForecastNeedsTwoFullDays_andTheSameCycle() {
        assertNull(forecast(listOf(100)))
        assertNull(forecast(emptyList()))
        assertEquals(28, forecast(listOf(100, 200))!!.daysLeft + 1)
        assertNull(DataPlanBurnRate.forecast(DailyMobileUse(june, listOf(1, 2, 3)), PlanUsage(june.plusMonths(1), 5, null), 100))
        assertNull(DataPlanBurnRate.forecast(DailyMobileUse(june, listOf(1, 2, 3)), PlanUsage(june, null, null), 100))
    }

    @Test
    fun aPlanThatEndsEarlyIsSaidOnce_andAUsedUpPlanNotAgain() {
        fun rules(f: List<Long>, quota: Long) = IntelligenceEngine.evaluate(
            OmniUiState(
                dataPlanSettings = DataPlanSettings(mobileQuotaMb = quota),
                dailyMobileUse = DailyMobileUse(june, f.map { it * mb }), planUsage = PlanUsage(june, f.sum() * mb, null)
            ), 0L, "b"
        ).insights.map { it.ruleId }
        val days = List(5) { 300L }
        assertEquals(5, forecast(days, quotaMb = 3_000)!!.daysUntilEmpty)
        assertTrue("#115" in rules(days, 3_000))
        assertFalse("#115" in rules(days, 20_000))
        assertFalse("#115" in rules(days, 1_000))
    }

    @Test
    fun aHealthyPhoneWithoutAdbReachesAHundred_andLowStorageCostsOnce() {
        fun score(vararg codes: FailureCode) =
            IntelligenceEngine.evaluate(OmniUiState(activeFailures = codes.map { FailureDetection(it, "m") }), 0L, "b").healthScore
        assertEquals(100, score(FailureCode.READ_LOGS_RESTRICTED, FailureCode.NETWORK_STATS_RESTRICTED, FailureCode.SHIZUKU_BINDER_DEAD))
        assertEquals(95, score(FailureCode.READ_LOGS_RESTRICTED, FailureCode.USAGE_ACCESS_REVOKED))
        fun storage(totalGb: Long, freeGb: Long) = IntelligenceEngine.evaluate(
            OmniUiState(storage = StorageSnapshot(totalBytes = totalGb * 1024 * mb, freeBytes = freeGb * 1024 * mb)), 0L, "b"
        )
        assertEquals(90, storage(128, 5).healthScore)
        assertEquals(1, storage(128, 5).insights.count { "Storage" in it.title })
        assertEquals(94, storage(512, 40).healthScore)
        assertEquals(100, storage(128, 60).healthScore)
    }
}

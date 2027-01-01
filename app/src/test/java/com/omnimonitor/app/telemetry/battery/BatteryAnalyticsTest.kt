package com.omnimonitor.app.telemetry.battery

import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryAnalyticsTest {
    private val quarter = 15 * 60_000L

    /** [levels] every [stepMs], from [fromMs] on. */
    private fun samples(
        levels: List<Int>, charging: Boolean, fromMs: Long = 0L, boot: String = "a", stepMs: Long = quarter, utcOffset: Long = 1_800_000_000_000L
    ) = levels.mapIndexed { i, level ->
        val at = fromMs + i * stepMs
        BatterySampleEntity(
            timestampUtc = utcOffset + at, elapsedRealtimeMs = at, bootId = boot, levelPercent = level, temperatureC = 30f, voltageMv = 4_000,
            currentMicroAmps = 0, powerWatts = 0f, isCharging = charging, statusLabel = if (charging) "Charging" else "Discharging"
        )
    }

    @Test
    fun theRateStartsWhenThePhoneWasUnplugged() {
        // 80% last night, charged to 100% and now at 60%. Newest minus oldest would say -1.3% per hour and 45 hours left.
        val night = samples(List(20) { 80 - it / 10 }, charging = false)
        val charge = samples(List(8) { 78 + it * 3 }, charging = true, fromMs = 20 * quarter)
        val day = samples(List(21) { 100 - it * 2 }, charging = false, fromMs = 28 * quarter)
        val now = BatteryAnalytics.compute((night + charge + day).shuffled(), 60, isCharging = false)
        assertEquals(-8f, now.ratePercentPerHour!!, 0.01f)
        assertEquals("~7.5h remaining", now.etaSummary)
        assertEquals("-8.0 %/hr over 5.0 h", now.dischargeWindowSummary)
        assertEquals(21, now.sampleCount)
    }

    @Test
    fun aRestartAGapAndPluggingInStartANewMeasurement() {
        val before = samples(List(10) { 90 - it * 5 }, charging = false)
        val afterBoot = samples(listOf(40, 40, 39), charging = false, boot = "b", utcOffset = 1_800_000_000_000L + 10 * quarter)
        assertNull(BatteryAnalytics.compute(before + afterBoot, 39, false).ratePercentPerHour)
        val afterGap = samples(listOf(40, 40, 39), charging = false, fromMs = 10 * quarter + BatterySegments.LONGEST_GAP_MS)
        val gap = BatteryAnalytics.compute(before + afterGap, 39, false)
        assertEquals(BatteryAnalytics.STILL_MEASURING, gap.etaSummary)
        assertEquals("the last one that was long enough", "-20.0 %/hr over 2.3 h", gap.dischargeWindowSummary)
        // Just plugged in: no sample says so yet.
        assertEquals(BatteryAnalytics.STILL_MEASURING, BatteryAnalytics.compute(before, 45, isCharging = true).etaSummary)
    }

    @Test
    fun tooLittleIsNotAMeasurement() {
        assertNull(BatteryAnalytics.compute(emptyList(), 50, false).ratePercentPerHour)
        assertNull("3 samples", BatteryAnalytics.compute(samples(listOf(50, 49, 48), false), 48, false).ratePercentPerHour)
        val quick = samples(List(20) { 50 - it / 10 }, false, stepMs = 45_000L)
        assertNull("15 minutes", BatteryAnalytics.compute(quick, 49, false).ratePercentPerHour)
    }

    @Test
    fun aNoisyFlatLineIsSteady_andOneOddReadingDoesNotDecide() {
        val noisy = samples(List(30) { if (it % 2 == 0) 50 else 51 }, charging = false)
        assertEquals("Steady (<0.5%/hr)", BatteryAnalytics.compute(noisy, 50, false).etaSummary)
        val odd = samples(List(40) { 80 - it } + 47, charging = false)
        assertEquals(-4f, BatteryAnalytics.compute(odd, 40, false).ratePercentPerHour!!, 0.3f)
    }

    @Test
    fun chargingPromisesNothingAboveEighty() {
        val fast = samples(List(6) { 20 + it * 10 }, charging = true)
        assertEquals("~0.8h to 100%", BatteryAnalytics.compute(fast, 70, true).etaSummary)
        assertEquals("Charging slows down above 80%", BatteryAnalytics.compute(fast, 85, true).etaSummary)
        val stuck = samples(List(20) { 100 }, charging = true)
        assertEquals("Full", BatteryAnalytics.compute(stuck, 100, true).etaSummary)
        assertEquals(0f, BatteryAnalytics.compute(stuck, 100, true).ratePercentPerHour!!, 0.001f)
    }
}

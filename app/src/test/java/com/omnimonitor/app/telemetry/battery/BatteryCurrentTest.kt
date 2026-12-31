package com.omnimonitor.app.telemetry.battery

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BatteryCurrentTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun sample(raw: Int, status: Int): BatterySnapshot {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_STATUS, status)
                .putExtra(BatteryManager.EXTRA_VOLTAGE, 4_000)
        )
        shadowOf(context.getSystemService(BatteryManager::class.java))
            .setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, raw)
        return BatteryTelemetry(context).sample()
    }

    @Test
    fun bothUnitsGiveTheSameWatts() {
        val milli = sample(-450, BatteryManager.BATTERY_STATUS_DISCHARGING)
        assertEquals(-450_000, milli.currentMicroAmps)
        assertEquals(-1.8f, milli.powerWatts, 0.001f)
        assertEquals(12f, sample(3_000, BatteryManager.BATTERY_STATUS_CHARGING).powerWatts, 0.001f)
        // The Moto G34 reports microamperes, negative while charging.
        assertEquals(12f, sample(-3_000_000, BatteryManager.BATTERY_STATUS_CHARGING).powerWatts, 0.001f)
    }

    @Test
    fun aPhoneThatOnceProvedMicroampsIsNeverMultiplied() {
        sample(-300_000, BatteryManager.BATTERY_STATUS_DISCHARGING)
        assertEquals(5_000, sample(5_000, BatteryManager.BATTERY_STATUS_CHARGING).currentMicroAmps)
    }

    @Test
    fun aFullBatteryAndAMissingValueStayAsTheyAre() {
        assertEquals(120, BatteryCurrent.microAmps(120, "Full", provenMicro = false))
        assertNull(BatteryCurrent.microAmps(Int.MIN_VALUE, "Charging", provenMicro = false))
    }
}

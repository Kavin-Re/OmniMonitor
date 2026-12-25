package com.omnimonitor.app.telemetry.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SensorUtilitiesTest {
    @Test
    fun computeUtilities_handlesEmptyReadingsGracefully() {
        val snap = SensorTelemetry.computeUtilities(emptyList(), 55)
        assertEquals(55, snap.totalDiscoveredSensors)
        assertNull(snap.compassDegrees)
        assertNull(snap.pressureHpa)
        assertNull(snap.estimatedAltitudeMeters)
    }

    @Test
    fun computeUtilities_ignoresNonPositivePressure() {
        val zeroPressure = SensorReading(
            type = android.hardware.Sensor.TYPE_PRESSURE,
            name = "Barometer",
            vendor = "Test",
            powerMa = 0.1f,
            formattedValues = "0.00"
        )
        val snap = SensorTelemetry.computeUtilities(listOf(zeroPressure), 1)
        assertNull(snap.pressureHpa)
        assertNull(snap.estimatedAltitudeMeters)
    }
}

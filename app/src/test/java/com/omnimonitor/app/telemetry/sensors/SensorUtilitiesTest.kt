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
}

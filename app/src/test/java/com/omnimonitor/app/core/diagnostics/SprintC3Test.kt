package com.omnimonitor.app.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

class SprintC3Test {
    @Test
    fun hardwareSelfTest_summarizesPassRate() {
        val sample = listOf(
            HardwareTestResult("accel", "Accelerometer", SelfTestStatus.PASS, "ok"),
            HardwareTestResult("gyro", "Gyroscope", SelfTestStatus.PASS, "ok"),
            HardwareTestResult("baro", "Barometer", SelfTestStatus.UNAVAILABLE, "none"),
            HardwareTestResult("mag", "Magnetometer", SelfTestStatus.FAIL, "err")
        )
        assertEquals(50, HardwareSelfTestSuite.summarizePassRate(sample))
    }
}

package com.omnimonitor.sentinel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentinelDetectorsTest {

    @Test
    fun gnssSpoofDetectorFlagsUniformCn0AndClockJump() {
        val spoofed = GnssSpoofDetector.analyzeMeasurements(
            cn0DbHzList = listOf(42.1, 42.3, 42.0, 42.2, 42.4),
            agcDbList = listOf(-14.5, -14.0),
            clockDiscontinuityDelta = 2,
            mockFlag = false
        )
        assertTrue(spoofed.agcCn0Anomaly)
        assertTrue(spoofed.clockJumpAnomaly)
        assertEquals(SurveillanceSeverity.CRITICAL, spoofed.severity)

        val nominal = GnssSpoofDetector.analyzeMeasurements(
            cn0DbHzList = listOf(22.0, 31.5, 38.0, 44.2),
            agcDbList = listOf(-2.0, -1.5),
            clockDiscontinuityDelta = 0,
            mockFlag = false
        )
        assertFalse(nominal.agcCn0Anomaly)
        assertFalse(nominal.clockJumpAnomaly)
        assertEquals(SurveillanceSeverity.INFO, nominal.severity)
    }

    @Test
    fun callTappingDetectorFlagsNonDialerCaptureAndThirdPartyAccessibilityDuringCall() {
        val findings = CallTappingDetector.evaluate(
            isCallActive = true,
            defaultDialerPackage = "com.google.android.dialer",
            activeCaptures = listOf(
                ActiveAudioCaptureInfo(audioSource = 4 /* VOICE_CALL */, packageName = "com.spy.recorder")
            ),
            nonSystemAccessibilityPackages = listOf("com.spy.a11y")
        )
        assertEquals(2, findings.size)
        assertTrue(findings.all { it.severity == SurveillanceSeverity.CRITICAL })
    }

    @Test
    fun rfIntegrityMonitorFlags5gTo2gDowngradeAndCellJump() {
        val downgraded = RfAndGnssIntegrityMonitor.evaluateCellTransition(
            previousGen = "5G",
            currentGen = "2G",
            previousCellKey = "NR:12345:10",
            currentCellKey = "GSM:999:1"
        )
        assertTrue(downgraded.downgradedTo2G)
        assertEquals(SurveillanceSeverity.CRITICAL, downgraded.severity)

        val jumped = RfAndGnssIntegrityMonitor.evaluateCellTransition(
            previousGen = "2G",
            currentGen = "2G",
            previousCellKey = "GSM:100:1",
            currentCellKey = "GSM:200:2"
        )
        assertTrue(jumped.cellIdentityJump)
        assertEquals(SurveillanceSeverity.CRITICAL, jumped.severity)

        val isolated = RfAndGnssIntegrityMonitor.evaluateCellTransition(
            previousGen = "2G",
            currentGen = "2G",
            previousCellKey = "GSM:100:1",
            currentCellKey = "GSM:100:1",
            neighborCount = 0
        )
        assertEquals(SurveillanceSeverity.WARNING, isolated.severity)
        assertTrue(isolated.cellSummary.contains("0 neighbor cells"))

        val strong2g = RfAndGnssIntegrityMonitor.evaluateCellTransition(
            previousGen = "2G",
            currentGen = "2G",
            previousCellKey = "GSM:100:1",
            currentCellKey = "GSM:100:1",
            neighborCount = 2,
            registered2gDbm = -42
        )
        assertEquals(SurveillanceSeverity.WARNING, strong2g.severity)
        assertTrue(strong2g.cellSummary.contains("-42 dBm"))
    }

    @Test
    fun silentSmsRadioLogParser_countsTypeZeroIndicators() {
        val sample = """
            12-29 22:00:01.100 D/GsmInboundSmsHandler(1234): Received short message type 0, do not display or store
            12-29 22:00:02.200 D/Telephony(1234): Normal state update
            12-29 22:05:11.300 D/InboundSmsHandler(1234): handling type 0 pdu
        """.trimIndent()
        assertEquals(2, RfAndGnssIntegrityMonitor.parseRadioLogSilentSms(sample))
        assertEquals(0, RfAndGnssIntegrityMonitor.parseRadioLogSilentSms("Normal log line"))
    }
}

package com.omnimonitor.sentinel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtisEngineTest {

    @Test
    fun contextCorrelatorClassifiesExpectedUnexplainedAndInsufficientEvidence() {
        val screenOffMic = SensorActivationEvent(
            timestampMs = 1_000L,
            sensorType = "MICROPHONE",
            detail = "Mic active while SCREEN OFF",
            screenInteractive = false,
            attributedPackage = "com.unknown.app",
            severity = SurveillanceSeverity.CRITICAL
        )
        val res1 = AtisContextCorrelator.classifySensorEvent(
            event = screenOffMic,
            isCallActive = false,
            foregroundPackage = null,
            shizukuAvailable = true
        )
        assertEquals(AtisClassification.UNEXPLAINED, res1.classification)

        val callMic = SensorActivationEvent(
            timestampMs = 2_000L,
            sensorType = "MICROPHONE",
            detail = "Mic active during call",
            screenInteractive = true,
            attributedPackage = null,
            severity = SurveillanceSeverity.WARNING
        )
        val res2 = AtisContextCorrelator.classifySensorEvent(
            event = callMic,
            isCallActive = true,
            foregroundPackage = "com.google.android.dialer",
            shizukuAvailable = false
        )
        assertEquals(AtisClassification.EXPECTED_CONSISTENT, res2.classification)

        val unattributedCam = SensorActivationEvent(
            timestampMs = 3_000L,
            sensorType = "CAMERA",
            detail = "Camera 0 opened",
            screenInteractive = true,
            attributedPackage = null,
            severity = SurveillanceSeverity.INFO
        )
        val res3 = AtisContextCorrelator.classifySensorEvent(
            event = unattributedCam,
            isCallActive = false,
            foregroundPackage = "com.android.camera",
            shizukuAvailable = false
        )
        assertEquals(AtisClassification.INSUFFICIENT_EVIDENCE, res3.classification)
    }

    @Test
    fun evidenceReportExporterProducesDeterministicSha256AndLimitations() {
        val ev = AtisEventEntity(
            id = 1L,
            timestampMs = 1_700_000_000_000L,
            eventType = "MICROPHONE",
            packageName = "com.example.app",
            classification = AtisClassification.UNEXPLAINED.label,
            evidenceSource = "SystemCallback",
            detail = "Mic active while screen off",
            limitations = "Does not prove recording"
        )
        val r1 = EvidenceReportExporter.exportMarkdown("Samsung Galaxy S24", listOf(ev), 1_700_000_010_000L)
        val r2 = EvidenceReportExporter.exportMarkdown("Samsung Galaxy S24", listOf(ev), 1_700_000_010_000L)

        assertEquals(64, r1.sha256Hex.length)
        assertEquals(r1.sha256Hex, r2.sha256Hex)
        assertTrue(r1.markdown.contains("Collection Limitations"))
        assertTrue(r1.markdown.contains(r1.sha256Hex))
        assertTrue(r1.markdown.contains("does not prove that the underlying operating-system report was truthful"))
    }
}

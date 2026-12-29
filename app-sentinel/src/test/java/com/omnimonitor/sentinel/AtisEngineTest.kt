package com.omnimonitor.sentinel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertTrue(r1.markdown.contains("Executive Summary"))
        assertTrue(r1.markdown.contains("Collection Limitations"))
        assertTrue(r1.markdown.contains("Digital Wax Seal"))
        assertTrue(r1.markdown.contains(r1.sha256Hex))
        assertTrue(r1.markdown.contains("does not prove that the underlying operating-system report was truthful"))
    }

    @Test
    fun extractPackageNameParsesDumpsysLinesCleanly() {
        assertEquals(
            "com.sec.android.app.camera",
            SensorSurveillanceMonitor.extractPackageName("Client: com.sec.android.app.camera (uid=10085)")
        )
        assertEquals(
            "com.whatsapp",
            SensorSurveillanceMonitor.extractPackageName("RecordThread package=com.whatsapp active=true")
        )
        assertNull(SensorSurveillanceMonitor.extractPackageName("No package on this line"))
    }

    @Test
    fun humanInstallerLabelTranslatesStoresPlainly() {
        assertEquals("Google Play Store", AppIdentityInspector.humanInstallerLabel("com.android.vending"))
        assertEquals("Samsung Galaxy Store", AppIdentityInspector.humanInstallerLabel("com.sec.android.app.samsungapps"))
        assertEquals("Manual APK / Browser install", AppIdentityInspector.humanInstallerLabel("com.google.android.packageinstaller"))
        assertEquals("ADB / Computer install", AppIdentityInspector.humanInstallerLabel("com.android.shell"))
        assertEquals("Pre-installed or unknown source", AppIdentityInspector.humanInstallerLabel(null))
    }

    @Test
    fun baselineSummaryAndGroundedQaProduceDeterministicAnswers() {
        val empty = AtisBaselineSummary.fromCounts(0, 0, 0, 0)
        assertTrue(empty.summaryText.contains("Building your personal 7/14-day baseline"))

        val active = AtisBaselineSummary.fromCounts(10, 2, 1, 28)
        assertTrue(active.summaryText.contains("2 need review"))
        assertTrue(active.summaryText.contains("2.0/day"))

        val greenDotAns = AtisGroundedQaEngine.answer(
            promptId = "green_dot",
            unexplainedCount = 0,
            screenOffMicCount = 0,
            latestAttributedApp = "com.whatsapp",
            shizukuAvailable = true,
            hasGnssWarning = false,
            hasRfWarning = false
        )
        assertTrue(greenDotAns.contains("com.whatsapp"))

        val screenOffAns = AtisGroundedQaEngine.answer(
            promptId = "screen_off",
            unexplainedCount = 1,
            screenOffMicCount = 2,
            latestAttributedApp = null,
            shizukuAvailable = false,
            hasGnssWarning = false,
            hasRfWarning = false
        )
        assertTrue(screenOffAns.contains("2 microphone activation(s)"))

        val safetyAns = AtisGroundedQaEngine.answer(
            promptId = "is_safe",
            unexplainedCount = 0,
            screenOffMicCount = 0,
            latestAttributedApp = null,
            shizukuAvailable = false,
            hasGnssWarning = false,
            hasRfWarning = false
        )
        assertTrue(safetyAns.contains("0 unexplained alerts"))
    }
}

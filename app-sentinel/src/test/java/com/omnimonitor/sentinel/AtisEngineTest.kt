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

    @Test
    fun gnssAndRfAndCallTappingDetectorsFlagRealAnomalies() {
        val spoofed = GnssSpoofDetector.analyzeGnssStatus(
            elevationsDeg = listOf(10f, 15f, 20f, 60f, 70f, 80f),
            cn0List = listOf(40.0f, 40.5f, 40.2f, 40.8f, 40.4f, 40.1f)
        )
        assertEquals(SurveillanceSeverity.WARNING, spoofed.severity)
        assertTrue(spoofed.agcCn0Anomaly)

        val normal = GnssSpoofDetector.analyzeGnssStatus(
            elevationsDeg = listOf(10f, 20f, 35f, 60f, 75f, 85f),
            cn0List = listOf(22f, 26f, 31f, 38f, 42f, 44f)
        )
        assertEquals(SurveillanceSeverity.INFO, normal.severity)

        val downgrade = RfAndGnssIntegrityMonitor.evaluateCellTransition("5G", "2G", "NR:1:2", "GSM:3:4")
        assertTrue(downgrade.downgradedTo2G)
        assertEquals(SurveillanceSeverity.CRITICAL, downgrade.severity)

        val callFindings = CallTappingDetector.evaluate(
            isCallActive = true,
            defaultDialerPackage = "com.google.android.dialer",
            activeCaptures = listOf(ActiveAudioCaptureInfo(1, "com.spy.recorder")),
            nonSystemAccessibilityPackages = emptyList()
        )
        assertEquals(1, callFindings.size)
        assertEquals(SurveillanceSeverity.CRITICAL, callFindings.first().severity)
    }

    @Test
    fun keyAttestationParserExtractsTeeRootOfTrust() {
        // Synthetic ASN.1 KeyDescription with Software(6)=empty, Tee(7)=[704]->SEQUENCE{OCTET(""), BOOL(true), ENUM(0)}
        val rotSeq = byteArrayOf(0x30, 0x08, 0x04, 0x00, 0x01, 0x01, 0xFF.toByte(), 0x0A, 0x01, 0x00)
        // [704] constructed tag = BF 85 40
        val tag704 = byteArrayOf(0xBF.toByte(), 0x85.toByte(), 0x40, rotSeq.size.toByte()) + rotSeq
        val teeAuth = byteArrayOf(0x30, tag704.size.toByte()) + tag704
        val emptyAuth = byteArrayOf(0x30, 0x00)
        val int0 = byteArrayOf(0x02, 0x01, 0x00)
        val oct0 = byteArrayOf(0x04, 0x00)
        // Indices 0..5 + 6(soft) + 7(tee)
        val body = int0 + int0 + int0 + int0 + oct0 + oct0 + emptyAuth + teeAuth
        val keyDesc = byteArrayOf(0x30, body.size.toByte()) + body
        val parsed = RfAndGnssIntegrityMonitor.parseKeyAttestationRootOfTrust(keyDesc)
        assertEquals("Verified (Green)" to true, parsed)
    }

    @Test
    fun heroSummaryNeverClaimsAllClearWhenPermissionsMissing() {
        val blind = AtisHeroSummary.compute(
            unexplainedCount = 0,
            warningCount = 0,
            hasUsageStats = false,
            hasPhoneState = false,
            hasLocation = false,
            shizukuAvailable = false
        )
        assertEquals("Setup Needed (Limited Checks)", blind.headline)
        assertEquals("Setup", blind.pillText)
        assertTrue(blind.isSetupIncomplete)

        val alert = AtisHeroSummary.compute(
            unexplainedCount = 2,
            warningCount = 0,
            hasUsageStats = true,
            hasPhoneState = true,
            hasLocation = true,
            shizukuAvailable = false
        )
        assertTrue(alert.isAlert)
        assertEquals("Check", alert.pillText)

        val clear = AtisHeroSummary.compute(
            unexplainedCount = 0,
            warningCount = 0,
            hasUsageStats = true,
            hasPhoneState = true,
            hasLocation = true,
            shizukuAvailable = true
        )
        assertEquals("All Clear in Exposed Signals", clear.headline)
        assertEquals("Consistent", clear.pillText)
    }
}

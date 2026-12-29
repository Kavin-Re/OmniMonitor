package com.omnimonitor.sentinel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtisCoreDepthTest {

    @Test
    fun baselineEngineDetectsPermissionEscalationSignerChangeAndSensorDeviation() {
        val initialRecord = AppIdentityRecord(
            packageName = "com.example.notes",
            appLabel = "Notes",
            versionName = "1.0",
            versionCode = 10L,
            isSystemApp = false,
            installerPackage = "com.android.vending",
            signingCertSha256 = "AA:BB:CC",
            grantedSensitivePermissions = emptyList(),
            specialAccessGrants = emptyList()
        )
        val (baseline, firstDiffs) = AtisBaselineEngine.diffAgainstBaseline(null, initialRecord, 1_000L)
        assertTrue(firstDiffs.isEmpty())
        assertTrue(AtisBaselineEngine.isSensorDeviation(baseline, "MICROPHONE"))

        val escalatedRecord = initialRecord.copy(
            versionCode = 11L,
            signingCertSha256 = "DD:EE:FF",
            grantedSensitivePermissions = listOf("RECORD_AUDIO"),
            specialAccessGrants = listOf("Overlay")
        )
        val (_, changes) = AtisBaselineEngine.diffAgainstBaseline(baseline, escalatedRecord, 2_000L)
        assertTrue(changes.any { it.changeType == "SIGNER_CHANGED" })
        assertTrue(changes.any { it.changeType == "PERM_ESCALATION" && it.detail.contains("RECORD_AUDIO") })
        assertTrue(changes.any { it.changeType == "VERSION_UPDATED" })

        val sensorEv = SensorActivationEvent(
            timestampMs = 3_000L,
            sensorType = "MICROPHONE",
            detail = "Mic active",
            screenInteractive = true,
            attributedPackage = "com.example.notes",
            severity = SurveillanceSeverity.WARNING
        )
        val classified = AtisContextCorrelator.classifySensorEvent(
            event = sensorEv,
            isCallActive = false,
            foregroundPackage = "com.example.notes",
            shizukuAvailable = true,
            baselineDeviation = AtisBaselineEngine.isSensorDeviation(baseline, "MICROPHONE")
        )
        assertEquals(AtisClassification.UNUSUAL, classified.classification)
    }

    @Test
    fun queryEngineAnswersGroundedInRecordsAndStatesGaps() {
        val ansEmpty = AtisQueryEngine.answer(
            AtisQueryEngine.PresetQuestion.UNEXPLAINED,
            events = emptyList(),
            changes = emptyList(),
            apps = emptyList()
        )
        assertTrue(ansEmpty.contains("Keep in mind:"))

        val ev = AtisEventEntity(
            id = 1L,
            timestampMs = 1_000L,
            eventType = "MICROPHONE",
            packageName = "com.spy.app",
            classification = AtisClassification.UNEXPLAINED.label,
            evidenceSource = "SystemCallback",
            detail = "Mic active while SCREEN OFF",
            limitations = "Not proof of recording"
        )
        val ansFlagged = AtisQueryEngine.answer(
            AtisQueryEngine.PresetQuestion.UNEXPLAINED,
            events = listOf(ev),
            changes = emptyList(),
            apps = emptyList()
        )
        assertTrue(ansFlagged.contains("com.spy.app"))
        assertTrue(ansFlagged.contains("check whether you were using the phone"))
    }
}

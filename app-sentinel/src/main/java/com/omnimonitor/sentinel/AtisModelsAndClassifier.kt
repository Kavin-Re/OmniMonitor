package com.omnimonitor.sentinel

/**
 * ATIS Section 3.4 investigative classifications.
 * Never represents an anomaly or classification as proof of compromise or cleanliness.
 */
enum class AtisClassification(val label: String) {
    EXPECTED_CONSISTENT("Expected / Consistent"),
    UNUSUAL("Unusual"),
    UNEXPLAINED("Unexplained"),
    INSUFFICIENT_EVIDENCE("Insufficient Evidence")
}

data class AtisEvidenceItem(
    val timestampMs: Long,
    val eventType: String,
    val packageName: String?,
    val classification: AtisClassification,
    val evidenceSource: String,
    val detail: String,
    val limitations: String
)

object AtisContextCorrelator {
    val ANDROID_LIMITATIONS = listOf(
        "Android privacy indicators and AppOps are not an independent, complete audit channel.",
        "CameraManager reports camera availability, not which physical lens another app selected.",
        "Without Shizuku/AppOps, AudioRecordingCallback does not identify the recording package.",
        "Third-party VoIP call state may not be exposed to TelephonyManager.",
        "A clean scan or valid app signature does not prove absence of compromise."
    )

    fun classifySensorEvent(
        event: SensorActivationEvent,
        isCallActive: Boolean,
        foregroundPackage: String?,
        shizukuAvailable: Boolean
    ): AtisEvidenceItem {
        val pkg = event.attributedPackage
        val (classification, limitation) = when {
            !event.screenInteractive -> {
                AtisClassification.UNEXPLAINED to
                    "Observed while screen was OFF. Requires user verification; not proof of covert recording."
            }
            isCallActive && (event.sensorType == "MICROPHONE" || event.sensorType == "CAMERA") -> {
                if (pkg == null && !shizukuAvailable) {
                    AtisClassification.EXPECTED_CONSISTENT to
                        "Matches active call context; unattributed because Shizuku/AppOps is unavailable."
                } else {
                    AtisClassification.EXPECTED_CONSISTENT to
                        "Consistent with active call context (${pkg ?: "system"})."
                }
            }
            pkg == null -> {
                AtisClassification.INSUFFICIENT_EVIDENCE to
                    if (shizukuAvailable) {
                        "Android did not expose a package attribution for this ${event.sensorType} event."
                    } else {
                        "Android does not expose another app's package for ${event.sensorType} without Shizuku/AppOps."
                    }
            }
            foregroundPackage != null && pkg == foregroundPackage -> {
                AtisClassification.EXPECTED_CONSISTENT to
                    "Matches current foreground app ($foregroundPackage)."
            }
            else -> {
                AtisClassification.UNUSUAL to
                    "Attributed to $pkg while foreground was ${foregroundPackage ?: "unknown"}."
            }
        }

        val source = if (shizukuAvailable && pkg != null) {
            "SystemCallback + Shizuku dumpsys"
        } else {
            "Android Camera/Audio Callback"
        }

        return AtisEvidenceItem(
            timestampMs = event.timestampMs,
            eventType = event.sensorType,
            packageName = pkg,
            classification = classification,
            evidenceSource = source,
            detail = event.detail,
            limitations = limitation
        )
    }

    fun classifyCallFinding(finding: CallTappingFinding): AtisEvidenceItem {
        val classification = when (finding.severity) {
            SurveillanceSeverity.CRITICAL -> AtisClassification.UNEXPLAINED
            SurveillanceSeverity.WARNING -> AtisClassification.UNUSUAL
            SurveillanceSeverity.INFO -> AtisClassification.EXPECTED_CONSISTENT
        }
        return AtisEvidenceItem(
            timestampMs = finding.timestampMs,
            eventType = "CALL_CONTEXT",
            packageName = finding.suspiciousPackages.firstOrNull(),
            classification = classification,
            evidenceSource = "TelephonyManager / AudioManager / AccessibilityManager",
            detail = finding.detail,
            limitations = "Indicates concurrent audio/accessibility state; does not prove conversation recording."
        )
    }
}

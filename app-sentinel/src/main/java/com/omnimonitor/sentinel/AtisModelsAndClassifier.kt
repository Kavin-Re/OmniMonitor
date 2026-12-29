package com.omnimonitor.sentinel

/**
 * ATIS Section 3.4 investigative classifications.
 * Never represents an anomaly or classification as proof of compromise or cleanliness.
 */
enum class AtisClassification(val label: String, val shortPillLabel: String) {
    EXPECTED_CONSISTENT("Expected / Consistent", "Consistent"),
    UNUSUAL("Unusual", "Unusual"),
    UNEXPLAINED("Unexplained", "Check"),
    INSUFFICIENT_EVIDENCE("Insufficient Evidence", "OS Limit")
}

data class AtisEvidenceItem(
    val timestampMs: Long,
    val eventType: String,
    val packageName: String?,
    val classification: AtisClassification,
    val evidenceSource: String,
    val detail: String,
    val limitations: String,
    val plainHeadline: String = detail
)

object AtisContextCorrelator {
    val ANDROID_LIMITATIONS = listOf(
        "Android's green privacy dot only shows a recent event, not a permanent history or proof of safety.",
        "Camera checks see when a lens opens, not which specific lens another app used.",
        "Without Shizuku enabled, Android hides which app opened the microphone.",
        "WhatsApp/Signal/Telegram calls may not appear as standard phone calls to Android.",
        "No unprivileged app can prove a phone is 100% clean — ATIS checks for observable clues."
    )

    fun humanEventTitle(eventType: String, classification: AtisClassification): String = when (eventType) {
        "CAMERA" -> when (classification) {
            AtisClassification.UNEXPLAINED -> "Camera opened while screen was off"
            AtisClassification.UNUSUAL -> "Camera opened outside active app"
            AtisClassification.EXPECTED_CONSISTENT -> "Camera used normally"
            AtisClassification.INSUFFICIENT_EVIDENCE -> "Camera opened (app hidden by Android)"
        }
        "MICROPHONE" -> when (classification) {
            AtisClassification.UNEXPLAINED -> "Microphone used while screen was off"
            AtisClassification.UNUSUAL -> "Microphone used by another app"
            AtisClassification.EXPECTED_CONSISTENT -> "Microphone used during call/app"
            AtisClassification.INSUFFICIENT_EVIDENCE -> "Microphone active (app hidden by Android)"
        }
        "SCREEN_CAPTURE" -> "Screen recording / casting active"
        "CALL_CONTEXT" -> when (classification) {
            AtisClassification.UNEXPLAINED -> "Unusual mic or helper active during call"
            AtisClassification.UNUSUAL -> "Call-related activity needs a quick look"
            else -> "Call state checked"
        }
        else -> eventType
    }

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
            limitations = limitation,
            plainHeadline = humanEventTitle(event.sensorType, classification)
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
            limitations = "Shows another audio or helper service was active during a call; verify if you started it.",
            plainHeadline = humanEventTitle("CALL_CONTEXT", classification)
        )
    }
}

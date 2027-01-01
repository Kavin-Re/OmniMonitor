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
) {
    fun toEntity() = AtisEventEntity(
        timestampMs = timestampMs,
        eventType = eventType,
        packageName = packageName,
        classification = classification.label,
        evidenceSource = evidenceSource,
        detail = detail,
        limitations = limitations
    )
}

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
        "BOOT" -> "Phone system may have been changed"
        "TAMPER" -> "Signs of root or hooking tools"
        "SCREEN_CAPTURE" -> "Screen recording / casting active"
        "CALL_CONTEXT" -> when (classification) {
            AtisClassification.UNEXPLAINED -> "Unusual mic or helper active during call"
            AtisClassification.UNUSUAL -> "Call-related activity needs a quick look"
            else -> "Call state checked"
        }
        else -> eventType
    }

    fun resolveForegroundPackage(
        context: android.content.Context,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        if (!com.omnimonitor.app.core.PermissionChecker.hasUsageStatsPermission(context)) return null
        val usm = context.getSystemService(android.content.Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager
            ?: return null
        var latestPkg: String? = null
        var latestTs = 0L
        runCatching {
            val events = usm.queryEvents(nowMs - 10 * 60_000L, nowMs)
            val ev = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED && ev.timeStamp >= latestTs) {
                    latestTs = ev.timeStamp
                    latestPkg = ev.packageName
                }
            }
        }
        return latestPkg
    }

    fun classifySensorEvent(
        event: SensorActivationEvent,
        call: CallContext,
        foregroundPackage: String?,
        shizukuAvailable: Boolean,
        deviationReasons: List<String> = emptyList()
    ): AtisEvidenceItem {
        val pkg = event.attributedPackage
        val duringCall = call.isActive && (event.sensorType == "MICROPHONE" || event.sensorType == "CAMERA")
        val (classification, limitation) = when {
            event.isClientSilenced -> {
                AtisClassification.EXPECTED_CONSISTENT to "Android delivered no audio to this app."
            }
            duringCall && pkg != null && pkg in call.callPackages -> {
                AtisClassification.EXPECTED_CONSISTENT to "$pkg is the app you are calling with."
            }
            duringCall && pkg == null -> {
                AtisClassification.INSUFFICIENT_EVIDENCE to
                    "A call is active, but Android hides which app this is. It may be the call itself."
            }
            duringCall && event.sensorType == "MICROPHONE" -> {
                AtisClassification.UNEXPLAINED to "$pkg records during a call and is not the app you are calling with."
            }
            !event.screenInteractive -> {
                AtisClassification.UNEXPLAINED to
                    "Observed while screen was OFF. Requires user verification; not proof of covert recording."
            }
            pkg == null -> {
                AtisClassification.INSUFFICIENT_EVIDENCE to
                    if (shizukuAvailable) {
                        "Android did not expose a package attribution for this ${event.sensorType} event."
                    } else {
                        "Android does not expose another app's package for ${event.sensorType} without Shizuku/AppOps."
                    }
            }
            deviationReasons.isNotEmpty() -> {
                AtisClassification.UNUSUAL to "Unusual for $pkg: ${deviationReasons.joinToString("; ")}."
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
        val classification = when {
            !finding.attributed -> AtisClassification.INSUFFICIENT_EVIDENCE
            finding.severity == SurveillanceSeverity.CRITICAL -> AtisClassification.UNEXPLAINED
            finding.severity == SurveillanceSeverity.WARNING -> AtisClassification.UNUSUAL
            else -> AtisClassification.EXPECTED_CONSISTENT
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

data class AtisBaselineSummary(
    val total7d: Int,
    val unexplained7d: Int,
    val unusual7d: Int,
    val total14d: Int,
    val summaryText: String
) {
    companion object {
        fun fromCounts(total7d: Int, unexplained7d: Int, unusual7d: Int, total14d: Int): AtisBaselineSummary {
            val avgPerDay = if (total14d > 0) total14d / 14.0 else 0.0
            val text = when {
                total14d == 0 -> "Building your personal 7/14-day baseline — keep ATIS open or run periodic scans."
                unexplained7d > 0 -> "Last 7 days: $total7d events ($unexplained7d need review, $unusual7d unusual). 14-day average: ${"%.1f".format(java.util.Locale.US, avgPerDay)}/day."
                else -> "Last 7 days: $total7d events, 0 unexplained alerts. 14-day average: ${"%.1f".format(java.util.Locale.US, avgPerDay)}/day."
            }
            return AtisBaselineSummary(total7d, unexplained7d, unusual7d, total14d, text)
        }
    }
}

data class AtisQaPrompt(
    val id: String,
    val question: String
)

object AtisGroundedQaEngine {
    val PROMPTS = listOf(
        AtisQaPrompt("green_dot", "Why did the green dot show up?"),
        AtisQaPrompt("screen_off", "Was my mic used while screen was off?"),
        AtisQaPrompt("is_safe", "Is my phone safe?"),
        AtisQaPrompt("no_pkg", "Why can't ATIS name every app?")
    )

    fun answer(
        promptId: String,
        unexplainedCount: Int,
        screenOffMicCount: Int,
        latestAttributedApp: String?,
        shizukuAvailable: Boolean,
        hasGnssWarning: Boolean,
        hasRfWarning: Boolean
    ): String = when (promptId) {
        "green_dot" -> buildString {
            append("Android shows the green dot whenever an app or system service (like camera, Face Unlock, voice typing, or a call) opens the mic or camera. ")
            if (latestAttributedApp != null) {
                append("Most recently attributed app: $latestAttributedApp.")
            } else if (!shizukuAvailable) {
                append("Because Shizuku is off, Android hides which exact app triggered it — check the Live tab timestamp against what you had open.")
            } else {
                append("Check the Live or History tab to match the timestamp against what you were using.")
            }
        }
        "screen_off" -> if (screenOffMicCount > 0) {
            "Yes — ATIS recorded $screenOffMicCount microphone activation(s) while the screen was off. Tap the Live or History tab to inspect the timestamp and source."
        } else {
            "No screen-off microphone activations have been recorded in the current history. Keep in mind ATIS only sees events while running."
        }
        "is_safe" -> buildString {
            append("No unprivileged app can prove 100% safety, because advanced spyware can hide below Android's app layer. ")
            if (unexplainedCount == 0 && !hasGnssWarning && !hasRfWarning) {
                append("Right now, ATIS sees 0 unexplained alerts, 0 GPS spoof flags, and 0 2G downgrade flags in the signals Android exposes.")
            } else {
                append("Right now, ATIS flagged $unexplainedCount item(s) to review" +
                    (if (hasGnssWarning) ", plus a GPS signal check" else "") +
                    (if (hasRfWarning) ", plus a cellular 2G/tower check" else "") +
                    ".")
            }
        }
        "no_pkg" -> if (shizukuAvailable) {
            "Shizuku is connected, so ATIS can read system audio/camera attribution when Android exposes it. Some system services or brief hardware opens still omit a package name."
        } else {
            "For privacy isolation, standard Android apps are blocked from seeing which *other* app opened the microphone or camera. Connecting Shizuku lets ATIS read Android's system attribution logs locally."
        }
        else -> "Select one of the grounded questions above to inspect your current ATIS state."
    }
}

data class AtisHeroSummary(
    val headline: String,
    val pillText: String,
    val isSetupIncomplete: Boolean,
    val isAlert: Boolean
) {
    companion object {
        fun compute(
            unexplainedCount: Int,
            warningCount: Int,
            hasUsageStats: Boolean,
            hasPhoneState: Boolean,
            hasLocation: Boolean,
            shizukuAvailable: Boolean
        ): AtisHeroSummary {
            val missing = buildList {
                if (!hasPhoneState) add("Phone")
                if (!hasLocation) add("Location")
                if (!hasUsageStats) add("Usage Access")
            }
            return when {
                unexplainedCount > 0 -> AtisHeroSummary(
                    headline = "$unexplainedCount Item(s) Need Your Review",
                    pillText = "Check",
                    isSetupIncomplete = missing.isNotEmpty(),
                    isAlert = true
                )
                !hasUsageStats || !hasPhoneState || !hasLocation -> AtisHeroSummary(
                    headline = "Setup Needed (Limited Checks)",
                    pillText = "Setup",
                    isSetupIncomplete = true,
                    isAlert = false
                )
                warningCount > 0 -> AtisHeroSummary(
                    headline = "$warningCount Unusual Signal(s) Noted",
                    pillText = "Unusual",
                    isSetupIncomplete = missing.isNotEmpty(),
                    isAlert = false
                )
                else -> AtisHeroSummary(
                    headline = if (shizukuAvailable) "All Clear in Exposed Signals" else "All Clear (Basic Visibility)",
                    pillText = if (shizukuAvailable) "Consistent" else "OS Limit",
                    isSetupIncomplete = missing.isNotEmpty(),
                    isAlert = false
                )
            }
        }
    }
}

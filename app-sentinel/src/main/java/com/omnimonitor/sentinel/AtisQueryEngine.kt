package com.omnimonitor.sentinel

/**
 * ATIS Section 3.10 — Grounded Local Security Intelligence Q&A.
 * Answers questions strictly from collected local records and explicitly states evidence gaps.
 */
object AtisQueryEngine {
    enum class PresetQuestion(val prompt: String) {
        UNEXPLAINED("Anything suspicious or unexplained?"),
        CHANGES_24H("What changed in the last 24h?"),
        SENSITIVE_PERMS("Which apps have mic/camera/special access?"),
        MIC_CAMERA_WHY("Why did my mic or camera turn on?")
    }

    fun answer(
        question: PresetQuestion,
        events: List<AtisEventEntity>,
        changes: List<PermissionChangeEntity>,
        apps: List<AppIdentityRecord>,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val labelByPkg = apps.associate { it.packageName to it.appLabel }
        fun humanApp(pkg: String?): String = when {
            pkg.isNullOrBlank() -> "Hidden by Android"
            else -> labelByPkg[pkg]?.let { "$it ($pkg)" } ?: pkg
        }
        return when (question) {
            PresetQuestion.UNEXPLAINED -> {
                val flagged = events.filter {
                    it.classification == AtisClassification.UNEXPLAINED.label ||
                        it.classification == AtisClassification.UNUSUAL.label
                }
                if (flagged.isEmpty()) {
                    "Nothing unexplained or unusual is recorded in your saved timeline.\n\nKeep in mind: Android only logs sensor opens while ATIS's background monitor is running."
                } else {
                    buildString {
                        appendLine("Found ${flagged.size} item(s) to double-check:")
                        flagged.take(6).forEach { e ->
                            appendLine("• ${e.eventType} (${humanApp(e.packageName)}): ${e.detail}")
                        }
                        appendLine("\nNote: These flags mean the timing or context looked unusual — check whether you were using the phone then.")
                    }.trim()
                }
            }

            PresetQuestion.CHANGES_24H -> {
                val cutoff = nowMs - 24 * 60 * 60_000L
                val recent = changes.filter { it.timestampMs >= cutoff }
                if (recent.isEmpty()) {
                    "No new app installs, permission escalations, app updates, or signing-key changes in the last 24 hours."
                } else {
                    buildString {
                        appendLine("${recent.size} app or permission change(s) in the last 24 hours:")
                        recent.take(8).forEach { c ->
                            appendLine("• ${humanApp(c.packageName)}: ${c.detail}")
                        }
                    }.trim()
                }
            }

            PresetQuestion.SENSITIVE_PERMS -> {
                val high = apps.filter { it.grantedSensitivePermissions.isNotEmpty() || it.specialAccessGrants.isNotEmpty() }
                    .take(8)
                if (high.isEmpty()) {
                    "No user-installed apps currently hold sensitive mic, camera, location, or special-access permissions."
                } else {
                    buildString {
                        appendLine("Top ${high.size} installed apps with sensitive permissions:")
                        high.forEach { a ->
                            val perms = a.grantedSensitivePermissions.joinToString()
                            val special = a.specialAccessGrants.joinToString()
                            val summary = listOfNotNull(
                                perms.takeIf { it.isNotBlank() }?.let { "Permissions: $it" },
                                special.takeIf { it.isNotBlank() }?.let { "Special: $it" }
                            ).joinToString(" • ")
                            appendLine("• ${a.appLabel} (${AppIdentityInspector.humanInstallerLabel(a.installerPackage)}): $summary")
                        }
                    }.trim()
                }
            }

            PresetQuestion.MIC_CAMERA_WHY -> {
                val av = events.filter { it.eventType == "MICROPHONE" || it.eventType == "CAMERA" }
                if (av.isEmpty()) {
                    "No microphone or camera opens have been recorded yet.\n\nTip: Turn on the 24/7 Background Monitor on the Status tab so ATIS catches mic/camera opens even when closed."
                } else {
                    buildString {
                        appendLine("Recent mic/camera activity (${av.size} recorded):")
                        av.take(6).forEach { e ->
                            appendLine("• ${e.eventType} • ${humanApp(e.packageName)} — ${e.detail}")
                        }
                    }.trim()
                }
            }
        }
    }
}

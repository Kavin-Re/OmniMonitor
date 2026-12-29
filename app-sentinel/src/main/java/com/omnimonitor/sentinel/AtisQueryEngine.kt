package com.omnimonitor.sentinel

/**
 * ATIS Section 3.10 — Grounded Local Security Intelligence Q&A.
 * Answers questions strictly from collected local records and explicitly states evidence gaps.
 */
object AtisQueryEngine {
    enum class PresetQuestion(val prompt: String) {
        UNEXPLAINED("Show unexplained or unusual activity"),
        CHANGES_24H("What changed in the last 24 hours?"),
        SENSITIVE_PERMS("Which apps hold sensitive permissions or special access?"),
        MIC_CAMERA_WHY("Why were microphone or camera accessed?")
    }

    fun answer(
        question: PresetQuestion,
        events: List<AtisEventEntity>,
        changes: List<PermissionChangeEntity>,
        apps: List<AppIdentityRecord>,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        return when (question) {
            PresetQuestion.UNEXPLAINED -> {
                val flagged = events.filter {
                    it.classification == AtisClassification.UNEXPLAINED.label ||
                        it.classification == AtisClassification.UNUSUAL.label
                }
                if (flagged.isEmpty()) {
                    "No UNEXPLAINED or UNUSUAL events are currently recorded in the local timeline.\n\nGap: Android does not guarantee complete historical sensor logs when the monitor service is off or restricted."
                } else {
                    buildString {
                        appendLine("Found ${flagged.size} event(s) requiring review:")
                        flagged.take(8).forEach { e ->
                            appendLine("• [${e.classification}] ${e.eventType} (${e.packageName ?: "unattributed"}): ${e.detail}")
                        }
                        appendLine("\nNote: These labels indicate unexplained or baseline-deviating activity, not proof of compromise.")
                    }.trim()
                }
            }

            PresetQuestion.CHANGES_24H -> {
                val cutoff = nowMs - 24 * 60 * 60_000L
                val recent = changes.filter { it.timestampMs >= cutoff }
                if (recent.isEmpty()) {
                    "No app installs, permission escalations, version updates, or signer changes recorded in the last 24h.\n\nGap: Changes occurring before the first baseline snapshot are not retroactively visible."
                } else {
                    buildString {
                        appendLine("${recent.size} app/permission change(s) in the last 24h:")
                        recent.take(10).forEach { c ->
                            appendLine("• [${c.changeType}] ${c.packageName}: ${c.detail}")
                        }
                    }.trim()
                }
            }

            PresetQuestion.SENSITIVE_PERMS -> {
                val high = apps.filter { it.grantedSensitivePermissions.isNotEmpty() || it.specialAccessGrants.isNotEmpty() }
                    .take(10)
                if (high.isEmpty()) {
                    "No third-party apps with granted sensitive permissions were enumerated (check package-visibility / QUERY_ALL_PACKAGES)."
                } else {
                    buildString {
                        appendLine("Top ${high.size} user apps by sensitive & special-access grants:")
                        high.forEach { a ->
                            appendLine("• ${a.appLabel} (${a.packageName}): perms=[${a.grantedSensitivePermissions.joinToString()}], special=[${a.specialAccessGrants.joinToString()}]")
                        }
                    }.trim()
                }
            }

            PresetQuestion.MIC_CAMERA_WHY -> {
                val av = events.filter { it.eventType == "MICROPHONE" || it.eventType == "CAMERA" }
                if (av.isEmpty()) {
                    "No microphone or camera activations have been observed yet.\n\nGap: Live callbacks only observe activations while OmniSentinel's monitor service is running."
                } else {
                    buildString {
                        appendLine("Recent mic/camera observations (${av.size} total):")
                        av.take(8).forEach { e ->
                            appendLine("• ${e.eventType} [${e.classification}] pkg=${e.packageName ?: "unattributed"} — ${e.limitations}")
                        }
                    }.trim()
                }
            }
        }
    }
}

package com.omnimonitor.sentinel

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class ExportedEvidenceReport(
    val markdown: String,
    val sha256Hex: String
)

/**
 * ATIS Section 3.6 — Digital Forensic Evidence Engine.
 * Exports reviewable records with provenance, collection limitations, and a SHA-256 post-collection digest.
 */
object EvidenceReportExporter {
    fun exportMarkdown(
        deviceLabel: String,
        events: List<AtisEventEntity>,
        generatedAtMs: Long = System.currentTimeMillis()
    ): ExportedEvidenceReport {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val unexplainedCount = events.count { it.classification == AtisClassification.UNEXPLAINED.label }
        val unusualCount = events.count { it.classification == AtisClassification.UNUSUAL.label }
        val consistentCount = events.count { it.classification == AtisClassification.EXPECTED_CONSISTENT.label }
        val limitCount = events.count { it.classification == AtisClassification.INSUFFICIENT_EVIDENCE.label }

        val body = buildString {
            appendLine("# ATIS Evidence Report")
            appendLine()
            appendLine("- **Generated:** ${fmt.format(Date(generatedAtMs))}")
            appendLine("- **Device:** $deviceLabel")
            appendLine("- **Events Included:** ${events.size}")
            appendLine()
            appendLine("## Executive Summary (1-Minute Overview)")
            appendLine("- **Needs Check (Unexplained):** $unexplainedCount")
            appendLine("- **Unusual:** $unusualCount")
            appendLine("- **Consistent with Normal Use:** $consistentCount")
            appendLine("- **Hidden by OS Limits:** $limitCount")
            appendLine(
                "- **Plain Summary:** " + when {
                    events.isEmpty() -> "No sensor or call-check events were recorded in this window."
                    unexplainedCount > 0 -> "$unexplainedCount event(s) occurred while the screen was off or during an unusual call state — review the rows marked Unexplained below."
                    else -> "No unexplained screen-off sensor or call-tapping alerts in this export."
                }
            )
            appendLine()
            appendLine("## Collection Limitations (What Android Does Not Guarantee)")
            AtisContextCorrelator.ANDROID_LIMITATIONS.forEach { lim ->
                appendLine("- $lim")
            }
            appendLine()
            appendLine("## Recorded Events")
            appendLine("| Timestamp (UTC) | Type | Package | Classification | Source | Detail | Limitations |")
            appendLine("|---|---|---|---|---|---|---|")
            events.forEach { ev ->
                fun clean(s: String?) = (s ?: "-").replace("|", "\\|").replace("\n", " ").replace("\r", " ")
                appendLine(
                    "| ${fmt.format(Date(ev.timestampMs))} | ${clean(ev.eventType)} | ${clean(ev.packageName)} | ${clean(ev.classification)} | ${clean(ev.evidenceSource)} | ${clean(ev.detail)} | ${clean(ev.limitations)} |"
                )
            }
        }
        val sha256 = sha256Hex(body.toByteArray(Charsets.UTF_8))
        val full = buildString {
            append(body)
            appendLine()
            appendLine("---")
            appendLine("**Report SHA-256 (Digital Wax Seal):** `$sha256`")
            appendLine()
            appendLine("*Digital Wax Seal note: Think of this SHA-256 code like a tamper-evident wax seal. If anyone changes even one character of the report above after export, the SHA-256 will no longer match. It verifies file integrity after export; it does not prove that the underlying operating-system report was truthful.*")
        }
        return ExportedEvidenceReport(markdown = full, sha256Hex = sha256)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

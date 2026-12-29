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
        val body = buildString {
            appendLine("# ATIS Evidence Report")
            appendLine()
            appendLine("- **Generated:** ${fmt.format(Date(generatedAtMs))}")
            appendLine("- **Device:** $deviceLabel")
            appendLine("- **Events Included:** ${events.size}")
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
            appendLine("**Report SHA-256:** `$sha256`")
            appendLine()
            appendLine("*Integrity note: This SHA-256 digest detects modifications to this exported file after collection; it does not prove that the underlying operating-system report was truthful.*")
        }
        return ExportedEvidenceReport(markdown = full, sha256Hex = sha256)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

package com.omnimonitor.app.core.export

import com.omnimonitor.app.core.database.entity.DeviceEventEntity

object SafeReportExporter {
    private fun neutralizeCsvCell(raw: String): String {
        val sanitized = raw.replace("\r", " ").replace("\n", " ")
        val guarded = if (sanitized.firstOrNull() in setOf('=', '+', '-', '@', '\t', '\r')) {
            "'$sanitized"
        } else {
            sanitized
        }
        return "\"${guarded.replace("\"", "\"\"")}\""
    }
    fun escapeHtml(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun exportMarkdown(title: String, events: List<DeviceEventEntity>): String {
        val sb = StringBuilder()
        val safeTitle = title.replace("\n", " ").replace("\r", " ")
        sb.appendLine("# $safeTitle")
        sb.appendLine()
        sb.appendLine("| Timestamp (UTC) | Type | Source | Summary |")
        sb.appendLine("|---|---|---|---|")
        for (e in events) {
            val safeType = e.eventType.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
            val safeSource = e.source.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
            val safeSummary = e.summary.replace("|", "\\|").replace("\n", " ").replace("\r", " ")
            sb.appendLine("| ${e.timestampUtc} | $safeType | $safeSource | $safeSummary |")
        }
        return sb.toString()
    }

    fun exportSafeHtml(title: String, events: List<DeviceEventEntity>): String {
        val rows = events.joinToString("\n") { e ->
            "<tr><td>${e.timestampUtc}</td><td>${escapeHtml(e.eventType)}</td><td>${escapeHtml(e.source)}</td><td>${escapeHtml(e.summary)}</td></tr>"
        }
        return """
            <!DOCTYPE html>
            <html>
            <head><meta charset="utf-8"><title>${escapeHtml(title)}</title></head>
            <body>
            <h1>${escapeHtml(title)}</h1>
            <table border="1" cellspacing="0" cellpadding="6">
            <thead><tr><th>Timestamp UTC</th><th>Type</th><th>Source</th><th>Summary</th></tr></thead>
            <tbody>
            $rows
            </tbody>
            </table>
            </body>
            </html>
        """.trimIndent()
    }

    fun exportSafeCsv(events: List<DeviceEventEntity>): String {
        val sb = StringBuilder()
        sb.appendLine("timestamp_utc,event_type,source,summary")
        for (e in events) {
            sb.appendLine(
                listOf(
                    e.timestampUtc.toString(),
                    neutralizeCsvCell(e.eventType),
                    neutralizeCsvCell(e.source),
                    neutralizeCsvCell(e.summary)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }
}

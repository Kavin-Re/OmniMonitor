package com.omnimonitor.app.core.export

import com.omnimonitor.app.core.timeline.TimelineEvent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TelemetryExporter {
    private val formulaTriggers = charArrayOf('=', '+', '-', '@', '\t', '\r')

    fun neutralizeCsvCell(value: String): String {
        val trimmed = value.trimStart()
        val needsPrefix = (trimmed.isNotEmpty() && trimmed[0] in formulaTriggers) ||
            (value.isNotEmpty() && (value[0] == '\t' || value[0] == '\r'))
        val safe = if (needsPrefix) "'$value" else value
        return "\"${safe.replace("\"", "\"\"")}\""
    }

    fun timelineCsv(events: List<TimelineEvent>): String = buildString {
        append("id,timestampUtc,elapsedRealtimeMs,bootId,eventType,source,confidence,summary\n")
        events.forEach { e ->
            append("${e.id},${e.timestampUtc},${e.elapsedRealtimeMs},${neutralizeCsvCell(e.bootId)},")
            append("${neutralizeCsvCell(e.eventType)},${neutralizeCsvCell(e.source)},${e.confidence ?: ""},${neutralizeCsvCell(e.summary)}\n")
        }
    }

    fun timelineJson(events: List<TimelineEvent>): String {
        val arr = JSONArray()
        events.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("timestampUtc", e.timestampUtc)
                    put("elapsedRealtimeMs", e.elapsedRealtimeMs)
                    put("bootId", e.bootId)
                    put("eventType", e.eventType)
                    put("source", e.source)
                    put("confidence", e.confidence)
                    put("summary", e.summary)
                }
            )
        }
        return arr.toString(2)
    }

    fun sensorCsv(rows: List<Triple<Long, String, String>>): String = buildString {
        append("timestampUtc,sensor,values\n")
        rows.forEach { (ts, name, values) -> append("$ts,${neutralizeCsvCell(name)},${neutralizeCsvCell(values)}\n") }
    }

    fun fileName(kind: String, extension: String): String =
        "omnimonitor_${kind}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.$extension"
}

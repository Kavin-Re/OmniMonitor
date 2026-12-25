package com.omnimonitor.app.core.export

import android.content.Context
import android.os.Environment
import com.omnimonitor.app.core.timeline.TimelineEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

    fun exportTimelineCsv(context: Context, events: List<TimelineEvent>): File {
        val dir = exportDir(context)
        val file = File(dir, "omnimonitor_timeline_${stamp()}.csv")
        val sb = StringBuilder("id,timestampUtc,elapsedRealtimeMs,bootId,eventType,source,confidence,summary\n")
        events.forEach { e ->
            sb.append("${e.id},${e.timestampUtc},${e.elapsedRealtimeMs},${neutralizeCsvCell(e.bootId)},${neutralizeCsvCell(e.eventType)},${neutralizeCsvCell(e.source)},${e.confidence ?: ""},${neutralizeCsvCell(e.summary)}\n")
        }
        file.writeText(sb.toString())
        return file
    }

    fun exportTimelineJson(context: Context, events: List<TimelineEvent>): File {
        val dir = exportDir(context)
        val file = File(dir, "omnimonitor_timeline_${stamp()}.json")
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
        file.writeText(arr.toString(2))
        return file
    }

    fun exportSensorCsv(context: Context, rows: List<Triple<Long, String, String>>): File {
        val dir = exportDir(context)
        val file = File(dir, "omnimonitor_sensors_${stamp()}.csv")
        val sb = StringBuilder("timestampUtc,sensor,values\n")
        rows.forEach { (ts, name, values) ->
            sb.append("$ts,${neutralizeCsvCell(name)},${neutralizeCsvCell(values)}\n")
        }
        file.writeText(sb.toString())
        return file
    }

    fun exportLogsTxt(context: Context, lines: List<String>): File {
        val dir = exportDir(context)
        val file = File(dir, "omnimonitor_logs_${stamp()}.txt")
        file.writeText(lines.joinToString("\n"))
        return file
    }

    private fun exportDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        return File(base, "exports").apply { mkdirs() }
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}

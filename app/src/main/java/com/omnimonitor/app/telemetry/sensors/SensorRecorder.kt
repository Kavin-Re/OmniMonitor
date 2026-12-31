package com.omnimonitor.app.telemetry.sensors

import com.omnimonitor.app.core.export.TelemetryExporter
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream

/** Writes sensor values straight to a file, so a long recording needs no memory. Call it off the main thread. */
class SensorRecorder(private val file: File, private val maxBytes: Long = 50L * 1024 * 1024) {
    private var writer: BufferedWriter? = null
    private var written = 0L

    @Volatile
    var rows = 0
        private set

    @Synchronized
    fun start() {
        stop()
        file.parentFile?.mkdirs()
        writer = file.bufferedWriter()
        rows = 0
        written = 0L
        write(TelemetryExporter.SENSOR_CSV_HEADER)
    }

    /** False when the file is full. */
    @Synchronized
    fun add(timestampUtc: Long, readings: List<SensorReading>): Boolean {
        if (writer == null || written >= maxBytes) return false
        readings.forEach { write(TelemetryExporter.sensorCsvRow(timestampUtc, it.name, it.formattedValues)) }
        rows += readings.size
        return true
    }

    @Synchronized
    fun stop() {
        writer?.close()
        writer = null
    }

    fun copyTo(out: OutputStream) {
        file.inputStream().use { it.copyTo(out) }
    }

    private fun write(line: String) {
        writer?.write(line)
        written += line.length
    }
}

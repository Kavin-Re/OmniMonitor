package com.omnimonitor.app.core.export

import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryExporterTest {
    @Test
    fun neutralizeCsvCell_prefixesFormulaTriggers() {
        assertEquals("\"'=CMD()\"", TelemetryExporter.neutralizeCsvCell("=CMD()"))
        assertEquals("\"'+1+1\"", TelemetryExporter.neutralizeCsvCell("+1+1"))
        assertEquals("\"'-2*3\"", TelemetryExporter.neutralizeCsvCell("-2*3"))
        assertEquals("\"'@SUM(A1)\"", TelemetryExporter.neutralizeCsvCell("@SUM(A1)"))
        assertEquals("\"'\\tmalicious\"".replace("\\t", "\t"), TelemetryExporter.neutralizeCsvCell("\tmalicious"))
        assertEquals("\"normal text\"", TelemetryExporter.neutralizeCsvCell("normal text"))
    }
}

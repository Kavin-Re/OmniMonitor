package com.omnimonitor.app

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class Batch4WorkstationAndBackupTest {

    @Test
    fun encryptedBackupV2RejectsTruncatedMultiChunkStreamWithFakeEof() {
        val plain = ByteArray(80_000) { (it % 251).toByte() }
        val pass = "workstation-pass-2026".toCharArray()
        val encrypted = EncryptedBackupEngine.encryptBytes(plain, pass)

        // Roundtrip works
        val decrypted = EncryptedBackupEngine.decryptBytes(encrypted, pass)
        assertTrue(plain.contentEquals(decrypted))

        // Truncate right after chunk 0 (5 magic + 16 salt + 4 len + 1 flag + 12 iv + encLen) and append 4-byte 0 EOF
        val firstEncLen = ByteBuffer.wrap(encrypted, 21, 4).int
        val afterFirstChunk = 21 + 4 + 1 + 12 + firstEncLen
        val truncatedWithFakeEof = ByteArrayOutputStream().apply {
            write(encrypted, 0, afterFirstChunk)
            write(ByteArray(4)) // 0 EOF sentinel
        }.toByteArray()

        var threw = false
        try {
            EncryptedBackupEngine.decryptBytes(truncatedWithFakeEof, pass)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected truncated stream without isFinal chunk to be rejected", threw)
    }

    @Test
    fun webCompanionAllowsMagicDnsOnlyWhenTailscaleBound() {
        assertTrue(
            WebCompanionServer.isAllowedHostAndOrigin(
                hostHeader = "pixel3a.tail1234.ts.net:8765",
                originHeader = "http://pixel3a.tail1234.ts.net:8765",
                boundPort = 8765,
                boundHost = "100.101.102.103"
            )
        )
        assertFalse(
            WebCompanionServer.isAllowedHostAndOrigin(
                hostHeader = "pixel3a.tail1234.ts.net:8765",
                originHeader = null,
                boundPort = 8765,
                boundHost = "127.0.0.1"
            )
        )
        assertFalse(
            WebCompanionServer.isAllowedHostAndOrigin(
                hostHeader = "100.101.102.103:8765",
                originHeader = "https://evil.example.com",
                boundPort = 8765,
                boundHost = "100.101.102.103"
            )
        )
    }

    @Test
    fun webCompanionBuildsDiagnosticsAndExitReasonsJson() {
        val ui = OmniUiState(
            apiDiagnostics = listOf(
                ApiDiagnosticItem("Battery Current", "Battery", CapabilityState.AVAILABLE, "450 mA")
            ),
            exitReasons = listOf(
                ExitReasonEntry("com.omnimonitor.app", "USER_REQUESTED", 1_700_000_000_000L, 100, 32_768L)
            )
        )
        val diagJson = WebCompanionServer.buildDiagnosticsJson(ui)
        val exitJson = WebCompanionServer.buildExitReasonsJson(ui)
        assertTrue(diagJson.contains("\"count\": 1"))
        assertTrue(diagJson.contains("Battery Current"))
        assertTrue(exitJson.contains("\"count\": 1"))
        assertTrue(exitJson.contains("USER_REQUESTED"))
        assertEquals(false, diagJson.contains("NaN"))
    }
}

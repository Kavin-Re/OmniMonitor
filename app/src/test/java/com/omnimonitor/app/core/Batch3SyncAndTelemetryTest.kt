package com.omnimonitor.app.core

import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.feature.lockout.RemoteRelayClient
import com.omnimonitor.app.telemetry.radio.InternetHealthResult
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class Batch3SyncAndTelemetryTest {
    @Test
    fun remoteRelayClient_separatesP2cAndC2pTopics() {
        val secret = ByteArray(20) { 7 }
        val p2c = RemoteRelayClient.deriveTopicName(secret, "PAIR1", "p2c")
        val c2p = RemoteRelayClient.deriveTopicName(secret, "PAIR1", "c2p")
        assertNotEquals(p2c, c2p)
    }

    @Test
    fun intelligenceEngine_routes110_112_113_andUsesWarnFor111() {
        assertEquals("settings", IntelligenceEngine.actionFor("#110").route)
        assertEquals("radio", IntelligenceEngine.actionFor("#111").route)
        assertEquals("cpu_ram", IntelligenceEngine.actionFor("#112").route)
        assertEquals("timeline", IntelligenceEngine.actionFor("#113").route)

        val state = OmniUiState(
            radio = RadioSnapshot(internetHealth = InternetHealthResult(summary = "Failed: SocketTimeoutException"))
        )
        val report = IntelligenceEngine.evaluate(state, nowUtc = 1000L, bootId = "b1")
        val rule111 = report.insights.first { it.ruleId == "#111" }
        assertEquals("WARN", rule111.severity)
    }

    @Test
    fun webCompanionServer_handlesBindExceptionGracefully() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val server = WebCompanionServer(stateProvider = { OmniUiState() })
            val state = server.start(port = occupied.localPort)
            assertFalse(state.isRunning)
        }
    }
}

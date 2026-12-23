package com.omnimonitor.app.core.web

import com.omnimonitor.app.core.OmniUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

data class WebCompanionState(
    val isRunning: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = 8765,
    val ephemeralToken: String = ""
)

class WebCompanionServer(
    private val stateProvider: () -> OmniUiState
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start(allowLan: Boolean = false, port: Int = 8765): WebCompanionState {
        stop()
        val token = generate256BitToken()
        val host = if (allowLan) "0.0.0.0" else "127.0.0.1"
        val socket = ServerSocket(port, 16, InetAddress.getByName(host))
        serverSocket = socket

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                launch { handleClient(client, token) }
            }
        }
        return WebCompanionState(isRunning = true, bindHost = host, port = port, ephemeralToken = token)
    }

    fun stop(): WebCompanionState {
        acceptJob?.cancel()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        return WebCompanionState(isRunning = false)
    }

    private fun handleClient(client: Socket, expectedToken: String) {
        client.use { sock ->
            sock.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1) ?: "/"

            var authHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Authorization:", ignoreCase = true)) {
                    authHeader = line.substringAfter(":").trim()
                }
            }

            if (!isAuthorized(authHeader, expectedToken)) {
                writeResponse(sock, "401 Unauthorized", "{\"error\":\"unauthorized\"}")
                return
            }

            val ui = stateProvider()
            val body = when (path) {
                "/api/status" -> buildStatusJson(ui)
                "/api/timeline" -> buildTimelineJson(ui)
                else -> JSONObject().apply {
                    put("endpoints", JSONArray(listOf("/api/status", "/api/timeline")))
                }.toString(2)
            }
            writeResponse(sock, "200 OK", body)
        }
    }

    private fun writeResponse(sock: Socket, status: String, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    companion object {
        fun generate256BitToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun isAuthorized(authHeader: String?, expectedToken: String): Boolean {
            if (authHeader == null || expectedToken.isEmpty()) return false
            val prefix = "Bearer "
            if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
            val provided = authHeader.substring(prefix.length).trim()
            return provided == expectedToken
        }

        fun buildStatusJson(ui: OmniUiState): String {
            return JSONObject().apply {
                put("healthScore", ui.healthScore)
                put("batteryPercent", ui.battery.levelPercent)
                put("batteryStatus", ui.battery.statusLabel)
                put("powerWatts", ui.battery.powerWatts)
                put("activeTransport", ui.radio.activeTransport)
                put("mobileBytes24h", ui.network.mobileBytes24h)
                put("tetheringBytes24h", ui.hotspot.tetheringBytes24h ?: JSONObject.NULL)
                put("screenTime24hMs", ui.screenTime.totalScreenTimeMs)
                put("storageFreeBytes", ui.storage.freeBytes)
            }.toString(2)
        }

        fun buildTimelineJson(ui: OmniUiState): String {
            val arr = JSONArray()
            ui.timelineSummary.events.take(50).forEach { ev ->
                arr.put(
                    JSONObject().apply {
                        put("id", ev.id)
                        put("timestampUtc", ev.timestampUtc)
                        put("eventType", ev.eventType)
                        put("source", ev.source)
                        put("summary", ev.summary)
                    }
                )
            }
            return arr.toString(2)
        }
    }
}

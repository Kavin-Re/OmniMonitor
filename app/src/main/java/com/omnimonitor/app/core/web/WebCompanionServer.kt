package com.omnimonitor.app.core.web

import com.omnimonitor.app.core.OmniUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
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
    private val stateProvider: () -> OmniUiState,
    private val peersProvider: () -> List<com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity> = { emptyList() },
    private val omniAuthValidator: ((String) -> Boolean)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private val activeClients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private var acceptJob: Job? = null

    fun start(
        @Suppress("UNUSED_PARAMETER") allowLan: Boolean = false,
        allowTailscale: Boolean = false,
        port: Int = 8765
    ): WebCompanionState {
        stop()
        val token = generate256BitToken()
        // Never serve plaintext HTTP on 0.0.0.0; bind strictly to 127.0.0.1 or opt-in Tailscale 100.64.0.0/10
        val host = if (allowTailscale) findTailscaleIpv4() ?: "127.0.0.1" else "127.0.0.1"
        val socket = try {
            ServerSocket(port, 16, InetAddress.getByName(host))
        } catch (_: Exception) {
            return WebCompanionState(isRunning = false, bindHost = host, port = port, ephemeralToken = "")
        }
        serverSocket = socket

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                clientScope.launch { handleClient(client, token, port, host) }
            }
        }
        return WebCompanionState(isRunning = true, bindHost = host, port = port, ephemeralToken = token)
    }

    fun stop(): WebCompanionState {
        acceptJob?.cancel()
        clientScope.coroutineContext.cancelChildren()
        activeClients.forEach { runCatching { it.close() } }
        activeClients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        return WebCompanionState(isRunning = false)
    }

    private suspend fun handleClient(client: Socket, expectedToken: String, boundPort: Int, boundHost: String) {
        activeClients.add(client)
        try {
            client.use { sock ->
            sock.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine()?.take(2048) ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            var authHeader: String? = null
            var hostHeader: String? = null
            var originHeader: String? = null
            var omniAuthHeader: String? = null
            var headerLines = 0
            while (headerLines < 64) {
                val line = reader.readLine() ?: break
                headerLines++
                if (line.length > 4096) {
                    writeResponse(sock, "431 Request Header Fields Too Large", "{\"error\":\"header_too_large\"}")
                    return
                }
                if (line.isEmpty()) break
                when {
                    line.startsWith("Authorization:", ignoreCase = true) ->
                        authHeader = line.substringAfter(":").trim()
                    line.startsWith("Host:", ignoreCase = true) ->
                        hostHeader = line.substringAfter(":").trim()
                    line.startsWith("Origin:", ignoreCase = true) ->
                        originHeader = line.substringAfter(":").trim()
                    line.startsWith("X-Omni-Auth:", ignoreCase = true) ->
                        omniAuthHeader = line.substringAfter(":").trim()
                }
            }

            if (!isAllowedHostAndOrigin(hostHeader, originHeader, boundPort, boundHost)) {
                writeResponse(sock, "403 Forbidden", "{\"error\":\"forbidden_host_or_origin\"}")
                return
            }

            if (path == "/" || path == "/index.html") {
                writeHtmlResponse(sock, buildConsoleHtml())
                return
            }

            if (!isAuthorized(authHeader, expectedToken)) {
                writeResponse(sock, "401 Unauthorized", "{\"error\":\"unauthorized\"}")
                return
            }

            if (method == "POST" && path.startsWith("/api/lockout/")) {
                val validOmniAuth = !omniAuthHeader.isNullOrBlank() && (omniAuthValidator?.invoke(omniAuthHeader) == true)
                if (!validOmniAuth) {
                    writeResponse(sock, "403 Forbidden", "{\"error\":\"valid_omni1_or_totp_required\"}")
                    return
                }
                writeResponse(sock, "200 OK", "{\"status\":\"accepted\"}")
                return
            }

            if (path == "/api/events") {
                streamPersistentSse(sock)
                return
            }

            val ui = stateProvider()
            val body = when (path) {
                "/api/status" -> buildStatusJson(ui)
                "/api/timeline" -> buildTimelineJson(ui)
                "/api/diagnostics" -> buildDiagnosticsJson(ui)
                "/api/exit-reasons" -> buildExitReasonsJson(ui)
                "/api/devices" -> buildDevicesJson(peersProvider())
                else -> JSONObject().apply {
                    put("endpoints", JSONArray(listOf("/", "/api/status", "/api/timeline", "/api/diagnostics", "/api/exit-reasons", "/api/devices", "/api/events")))
                }.toString(2)
            }
            writeResponse(sock, "200 OK", body)
            }
        } finally {
            activeClients.remove(client)
        }
    }

    private suspend fun streamPersistentSse(sock: Socket) {
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: keep-alive\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.flush()
        var ticks = 0
        while (scope.isActive && !sock.isClosed && ticks < 1800) {
            val singleLine = buildStatusJson(stateProvider()).replace("\n", " ").replace("\r", "")
            val payload = "event: status\ndata: $singleLine\n\n".toByteArray(Charsets.UTF_8)
            out.write(payload)
            out.flush()
            delay(2000L)
            ticks++
        }
    }

    private fun writeHtmlResponse(sock: Socket, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Cache-Control: no-store\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun writeSseEvent(sock: Socket, jsonPayload: String) {
        val singleLine = jsonPayload.replace("\n", " ").replace("\r", "")
        val payload = "event: status\ndata: $singleLine\n\n".toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        out.flush()
    }

    private fun buildConsoleHtml(): String = """
        <!doctype html>
        <html lang="en"><head><meta charset="utf-8"><title>OmniMonitor Workstation</title>
        <style>body{font-family:system-ui,sans-serif;background:#0f1114;color:#e6e8eb;margin:20px}nav button{margin-right:8px;padding:8px 12px;background:#1e232a;color:#e6e8eb;border:1px solid #333;border-radius:6px;cursor:pointer}pre{background:#16191e;padding:12px;border-radius:8px;overflow:auto;max-height:70vh}</style>
        </head><body><h2>OmniMonitor 4-Device Workstation Console</h2>
        <div><input id="tok" type="password" placeholder="Bearer token" style="width:320px;padding:6px"> <button onclick="load('/api/status')">Connect</button> <button onclick="stopSse()">Stop SSE</button></div>
        <nav style="margin:12px 0"><button onclick="startSse()">Live SSE</button><button onclick="load('/api/timeline')">Timeline</button><button onclick="load('/api/diagnostics')">Diagnostics</button><button onclick="load('/api/exit-reasons')">Exit Reasons</button><button onclick="load('/api/devices')">Devices</button><button onclick="clearOut()">Clear</button></nav>
        <pre id="out">Enter Bearer token from OmniMonitor Settings → Web Companion.</pre>
        <script>
        let sseCtrl=null;
        function stopSse(){if(sseCtrl){sseCtrl.abort();sseCtrl=null;}}
        async function load(p){stopSse();const t=document.getElementById('tok').value;const r=await fetch(p,{headers:{Authorization:'Bearer '+t}});document.getElementById('out').textContent=await r.text();}
        async function startSse(){stopSse();sseCtrl=new AbortController();const t=document.getElementById('tok').value;const out=document.getElementById('out');out.textContent='Streaming SSE...\\n';const r=await fetch('/api/events',{headers:{Authorization:'Bearer '+t},signal:sseCtrl.signal});const reader=r.body.getReader();const dec=new TextDecoder();while(true){const{value,done}=await reader.read();if(done)break;out.textContent=dec.decode(value,{stream:true});}}
        function clearOut(){stopSse();document.getElementById('out').textContent='';}
        </script>
        </body></html>
    """.trimIndent()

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
        fun buildDevicesJson(peers: List<com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity>): String {
            fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
            val items = peers.joinToString(",\n") { p ->
                """    {"peerId":"${esc(p.peerId)}","displayName":"${esc(p.displayName)}","role":"${esc(p.role)}","lastSeenUtc":${p.lastSeenUtc},"lastSyncedCycleKey":"${esc(p.lastSyncedCycleKey ?: "")}","status":"${esc(p.status)}"}"""
            }
            return "{\n  \"count\": ${peers.size},\n  \"devices\": [\n$items\n  ]\n}"
        }

        fun generate256BitToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun findTailscaleIpv4(): String? = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { nif ->
                    nif.isUp && !nif.isLoopback &&
                        (nif.name.startsWith("tun", ignoreCase = true) || nif.name.startsWith("tailscale", ignoreCase = true))
                }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .mapNotNull { it.hostAddress }
                .firstOrNull { isTailscaleCgnatIp(it) }
        }.getOrNull()

        fun isTailscaleCgnatIp(ip: String): Boolean {
            val octets = ip.split(".").mapNotNull { it.toIntOrNull() }
            return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127
        }

        private fun isMagicDnsHost(hostNoPort: String): Boolean =
            hostNoPort.endsWith(".ts.net") && hostNoPort.length > ".ts.net".length

        fun isAllowedHostAndOrigin(
            hostHeader: String?,
            originHeader: String?,
            boundPort: Int,
            boundHost: String = "127.0.0.1"
        ): Boolean {
            val h = hostHeader?.trim()?.lowercase() ?: return false
            val validHosts = mutableSetOf("127.0.0.1", "localhost", "127.0.0.1:$boundPort", "localhost:$boundPort")
            val tailscaleActive = isTailscaleCgnatIp(boundHost)
            if (tailscaleActive) {
                validHosts.add(boundHost.lowercase())
                validHosts.add("${boundHost.lowercase()}:$boundPort")
            }
            val hostNoPort = h.substringBefore(":")
            val hostOk = (h in validHosts) || (tailscaleActive && isMagicDnsHost(hostNoPort))
            if (!hostOk) return false
            if (!originHeader.isNullOrBlank()) {
                val o = originHeader.trim().lowercase()
                val originHost = o.removePrefix("http://").removePrefix("https://").substringBefore("/").substringBefore(":")
                val okOrigin = o == "http://127.0.0.1" ||
                    o == "http://localhost" ||
                    o.startsWith("http://127.0.0.1:") ||
                    o.startsWith("http://localhost:") ||
                    (tailscaleActive && (
                        o == "http://$boundHost" ||
                            o.startsWith("http://$boundHost:") ||
                            isMagicDnsHost(originHost)
                        ))
                if (!okOrigin) return false
            }
            return true
        }

        fun isAuthorized(authHeader: String?, expectedToken: String): Boolean {
            if (authHeader == null || expectedToken.isEmpty()) return false
            val prefix = "Bearer "
            if (!authHeader.startsWith(prefix, ignoreCase = true)) return false
            val provided = authHeader.substring(prefix.length).trim()
            return java.security.MessageDigest.isEqual(
                provided.toByteArray(Charsets.UTF_8),
                expectedToken.toByteArray(Charsets.UTF_8)
            )
        }

        fun buildStatusJson(ui: OmniUiState): String {
            val safeWatts = ui.battery.powerWatts.let { if (it.isFinite()) it else 0f }
            return JSONObject().apply {
                put("healthScore", ui.healthScore)
                put("batteryPercent", ui.battery.levelPercent)
                put("batteryStatus", ui.battery.statusLabel)
                put("powerWatts", safeWatts)
                put("activeTransport", ui.radio.activeTransport)
                put("mobileBytes24h", ui.network.mobileBytes24h)
                put("tetheringBytes24h", ui.hotspot.tetheringBytes24h ?: JSONObject.NULL)
                put("screenTime24hMs", ui.screenTime.totalScreenTimeMs)
                put("storageFreeBytes", ui.storage.freeBytes)
            }.toString(2)
        }

        fun buildDiagnosticsJson(ui: OmniUiState): String {
            fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
            val items = ui.apiDiagnostics.joinToString(",\n") { d ->
                """    {"name":"${esc(d.name)}","category":"${esc(d.category)}","state":"${d.state.name}","detail":"${esc(d.detail)}"}"""
            }
            return "{\n  \"count\": ${ui.apiDiagnostics.size},\n  \"diagnostics\": [\n$items\n  ]\n}"
        }

        fun buildExitReasonsJson(ui: OmniUiState): String {
            fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
            val items = ui.exitReasons.joinToString(",\n") { e ->
                """    {"processName":"${esc(e.processName)}","reason":"${esc(e.reason)}","timestampMs":${e.timestampMs},"importance":${e.importance},"pssKb":${e.pssKb}}"""
            }
            return "{\n  \"count\": ${ui.exitReasons.size},\n  \"exitReasons\": [\n$items\n  ]\n}"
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

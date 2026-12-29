package com.omnimonitor.app.telemetry.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class WifiChannelEstimate(
    val channel: Int,
    val frequencyMhz: Int,
    val apCount: Int,
    val strongestRssiDbm: Int
)

data class HttpInspectResult(
    val allowed: Boolean,
    val statusCode: Int = 0,
    val contentType: String? = null,
    val elapsedMs: Long = 0L,
    val error: String? = null
)

object NetworkDeepToolsC1 {
    fun resolveConnectionOwnerUid(
        context: Context,
        protocol: Int = OsConstants.IPPROTO_TCP,
        localIp: InetAddress,
        localPort: Int,
        remoteIp: InetAddress,
        remotePort: Int
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return -1
        return runCatching {
            cm.getConnectionOwnerUid(
                protocol,
                InetSocketAddress(localIp, localPort),
                InetSocketAddress(remoteIp, remotePort)
            )
        }.getOrDefault(-1)
    }

    suspend fun checkWifiBoundConnectivity(context: Context, timeoutMs: Long = 3_000L): Boolean = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@withContext false
        val latch = CountDownLatch(1)
        var reachable = false
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                reachable = runCatching {
                    network.socketFactory.createSocket().use { s ->
                        s.connect(InetSocketAddress("1.1.1.1", 443), timeoutMs.toInt())
                        true
                    }
                }.getOrDefault(false)
                latch.countDown()
            }
        }
        runCatching {
            cm.registerNetworkCallback(req, cb)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
        runCatching { cm.unregisterNetworkCallback(cb) }
        reachable
    }

    fun frequencyToWifiChannel(freqMhz: Int): Int = when {
        freqMhz == 2484 -> 14
        freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
        freqMhz in 5180..5885 -> (freqMhz - 5000) / 5
        freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
        else -> 0
    }

    fun buildWifiQrPayload(ssid: String, password: String, security: String = "WPA", hidden: Boolean = false): String {
        fun esc(v: String) = v.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:")
        return "WIFI:T:${esc(security)};S:${esc(ssid)};P:${esc(password)};H:$hidden;;"
    }

    fun enumerateSubnetHostsIpOnly(cidrPrefix24: String, maxHosts: Int = 254): List<String> {
        val base = cidrPrefix24.trim().removeSuffix("/24").removeSuffix(".0")
        val parts = base.split(".")
        if (parts.size != 3 || parts.any { it.toIntOrNull() !in 0..255 }) return emptyList()
        return (1..maxHosts.coerceIn(1, 254)).map { "${parts[0]}.${parts[1]}.${parts[2]}.$it" }
    }

    fun isSsrfBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isSiteLocalAddress) {
            return true
        }
        if (addr is Inet4Address) {
            val b = addr.address
            val first = b[0].toInt() and 0xFF
            val second = b[1].toInt() and 0xFF
            val third = b[2].toInt() and 0xFF
            // 0.0.0.0/8, 100.64.0.0/10 CGNAT, 169.254.0.0/16 metadata, 192.0.0.0/24, 198.18.0.0/15
            if (first == 0) return true
            if (first == 100 && second in 64..127) return true
            if (first == 169 && second == 254) return true
            if (first == 192 && second == 0 && third == 0) return true
            if (first == 198 && second in 18..19) return true
        } else if (addr is Inet6Address) {
            val b = addr.address
            // fc00::/7 Unique Local Addresses (ULA)
            if (b.isNotEmpty() && (b[0].toInt() and 0xFE) == 0xFC) return true
            // IPv4-mapped (::ffff:0:0/96) or IPv4-compatible (::/96)
            val prefixZero = (0..9).all { b[it] == 0.toByte() }
            val isV4Mapped = prefixZero && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
            val isV4Compat = prefixZero && b[10] == 0.toByte() && b[11] == 0.toByte()
            if (isV4Mapped || isV4Compat) {
                val v4 = runCatching { InetAddress.getByAddress(b.copyOfRange(12, 16)) }.getOrNull()
                if (v4 != null && isSsrfBlockedAddress(v4)) return true
            }
        }
        return false
    }

    suspend fun inspectHttpSsrfSafe(rawUrl: String, timeoutMs: Int = 4_000): HttpInspectResult = withContext(Dispatchers.IO) {
        val parsed = runCatching { URL(rawUrl.trim()) }.getOrNull()
            ?: return@withContext HttpInspectResult(allowed = false, error = "INVALID_URL")
        if (parsed.protocol != "https" && parsed.protocol != "http") {
            return@withContext HttpInspectResult(allowed = false, error = "UNSUPPORTED_SCHEME")
        }
        val addrs = runCatching { InetAddress.getAllByName(parsed.host) }.getOrNull()
            ?: return@withContext HttpInspectResult(allowed = false, error = "DNS_RESOLUTION_FAILED")
        if (addrs.any { isSsrfBlockedAddress(it) }) {
            return@withContext HttpInspectResult(allowed = false, error = "SSRF_PRIVATE_OR_METADATA_IP_BLOCKED")
        }
        val validatedAddr = addrs.firstOrNull()
            ?: return@withContext HttpInspectResult(allowed = false, error = "DNS_RESOLUTION_FAILED")

        val start = System.currentTimeMillis()
        return@withContext runCatching {
            val pinnedPort = if (parsed.port != -1) parsed.port else parsed.defaultPort
            val targetUrl = if (parsed.protocol == "https") {
                // Keep original hostname for TLS SNI & SAN certificate validation
                parsed
            } else {
                val hostLiteral = if (validatedAddr is Inet6Address) "[${validatedAddr.hostAddress}]" else validatedAddr.hostAddress
                URL(parsed.protocol, hostLiteral, pinnedPort, parsed.file)
            }
            val conn = (targetUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "HEAD"
                if (parsed.protocol == "http") {
                    setRequestProperty("Host", parsed.host)
                }
            }
            val (code, ctype) = try {
                conn.responseCode to conn.contentType
            } finally {
                conn.disconnect()
            }
            HttpInspectResult(
                allowed = true,
                statusCode = code,
                contentType = ctype,
                elapsedMs = System.currentTimeMillis() - start
            )
        }.getOrElse {
            HttpInspectResult(allowed = true, elapsedMs = System.currentTimeMillis() - start, error = it.message)
        }
    }

    private val SAFE_RDAP_TARGET = Regex("^[a-zA-Z0-9._:-]{1,253}$")

    suspend fun queryRdap(domainOrIp: String): String = withContext(Dispatchers.IO) {
        val target = domainOrIp.trim()
        if (!SAFE_RDAP_TARGET.matches(target) || target.contains("..")) {
            return@withContext "RDAP lookup rejected: invalid domain or IP"
        }
        val isIp = target.all { it.isDigit() || it == '.' || it == ':' }
        val url = if (isIp) "https://rdap.org/ip/$target" else "https://rdap.org/domain/$target"
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
            }
            try {
                conn.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    val read = reader.read(buf)
                    if (read > 0) String(buf, 0, read) else ""
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { "RDAP lookup unavailable: ${it.message}" }
    }
}

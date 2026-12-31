package com.omnimonitor.app.telemetry.radio

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

data class InternetHealthResult(
    val dnsLatencyMs: Long? = null,
    val tcpLatencyMs: Long? = null,
    val httpsLatencyMs: Long? = null,
    val httpStatusCode: Int? = null,
    val summary: String = "Not tested yet"
)

data class RadioSnapshot(
    val activeTransport: String = "Offline",
    val wifiRssiDbm: Int = 0,
    val wifiLinkSpeedMbps: Int = 0,
    val wifiFrequencyMhz: Int = 0,
    val cellularOperator: String = "Unknown",
    val cellularNetworkType: String = "Unknown",
    val privateDnsMode: String = "Off",
    val internetHealth: InternetHealthResult = InternetHealthResult()
)

class RadioTelemetry(private val context: Context) {
    @Volatile
    private var cachedWifiInfo: android.net.wifi.WifiInfo? = null
    @Volatile
    private var callbackRegistered = false

    @Synchronized
    private fun ensureWifiCallback(cm: ConnectivityManager?) {
        if (callbackRegistered || cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        callbackRegistered = runCatching {
            val req = android.net.NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                    (caps.transportInfo as? android.net.wifi.WifiInfo)?.let { cachedWifiInfo = it }
                }

                override fun onLost(network: android.net.Network) {
                    cachedWifiInfo = null
                }
            }
            cm.registerNetworkCallback(req, cb)
        }.isSuccess
    }

    @SuppressLint("MissingPermission")
    fun sample(existingHealth: InternetHealthResult = InternetHealthResult()): RadioSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ensureWifiCallback(cm)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val transport = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Other"
        }

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val wifiInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            cachedWifiInfo ?: (caps?.transportInfo as? android.net.wifi.WifiInfo) ?: wifiManager?.connectionInfo
        } else {
            wifiManager?.connectionInfo
        }

        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val operator = tm?.networkOperatorName?.ifBlank { "Unknown" } ?: "Unknown"
        val hasPhonePerm = context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val cellType = if (hasPhonePerm && tm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                networkTypeLabel(tm.dataNetworkType)
            } else {
                "Legacy"
            }
        } else if (hasPhonePerm) {
            "Unknown"
        } else {
            "Permission required"
        }

        val lp = cm?.getLinkProperties(cm.activeNetwork)
        val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lp != null && lp.isPrivateDnsActive) {
            val host = lp.privateDnsServerName
            if (!host.isNullOrBlank()) "Strict ($host)" else "Opportunistic"
        } else {
            "Off"
        }

        return RadioSnapshot(
            activeTransport = transport,
            wifiRssiDbm = wifiInfo?.rssi ?: 0,
            wifiLinkSpeedMbps = wifiInfo?.linkSpeed ?: 0,
            wifiFrequencyMhz = wifiInfo?.frequency ?: 0,
            cellularOperator = operator,
            cellularNetworkType = cellType,
            privateDnsMode = privateDns,
            internetHealth = existingHealth
        )
    }

    /**
     * Measures DNS resolution, TCP 443 connect, and HTTPS response latency (replaces unreliable ICMP ping).
     */
    fun runInternetHealthCheck(): InternetHealthResult {
        return try {
            val host = "connectivitycheck.gstatic.com"
            val t0 = SystemClock.elapsedRealtime()
            val addr = InetAddress.getByName(host)
            val dnsMs = SystemClock.elapsedRealtime() - t0

            val t1 = SystemClock.elapsedRealtime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(addr, 443), 3000)
            }
            val tcpMs = SystemClock.elapsedRealtime() - t1

            val t2 = SystemClock.elapsedRealtime()
            val conn = (URL("https://$host/generate_204").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                requestMethod = "GET"
            }
            val code = try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
            val httpsMs = SystemClock.elapsedRealtime() - t2

            InternetHealthResult(
                dnsLatencyMs = dnsMs,
                tcpLatencyMs = tcpMs,
                httpsLatencyMs = httpsMs,
                httpStatusCode = code,
                summary = if (code in 200..299) "Healthy (HTTP $code)" else "Degraded (HTTP $code)"
            )
        } catch (e: Exception) {
            InternetHealthResult(summary = "Failed: ${e.javaClass.simpleName}")
        }
    }

    private fun networkTypeLabel(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSPA -> "3G HSPA"
        TelephonyManager.NETWORK_TYPE_EDGE -> "2G EDGE"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "Unknown"
        else -> "Type $type"
    }
}

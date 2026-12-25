package com.omnimonitor.app.telemetry.firewall

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

data class FirewallPacketLog(
    val timestampMs: Long,
    val protocol: String,
    val destIp: String,
    val destPort: Int,
    val dnsQuery: String? = null,
    val isTrackerMatch: Boolean = false,
    val isGamingDomainMatch: Boolean = false
)

data class FirewallState(
    val isActive: Boolean = false,
    val blockedPackages: Set<String> = emptySet(),
    val gamingDomainPackEnabled: Boolean = false,
    val recentLogs: List<FirewallPacketLog> = emptyList()
)

/**
 * Lightweight local VPN firewall that drops traffic for user-selected packages
 * and parses IPv4 TCP/UDP/DNS headers on blocked packets for inspection.
 */
class LocalFirewallVpnService : VpnService() {
    private var tunInterface: ParcelFileDescriptor? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var readerJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFirewall()
            return START_NOT_STICKY
        }
        startOrRebuildTunnel()
        return START_STICKY
    }

    override fun onDestroy() {
        stopFirewall()
        scope.cancel()
        super.onDestroy()
    }

    private fun startOrRebuildTunnel() {
        readerJob?.cancel()
        tunInterface?.close()
        tunInterface = null
        val blocked = _state.value.blockedPackages
        if (blocked.isEmpty()) {
            _state.update { it.copy(isActive = false) }
            stopSelf()
            return
        }

        val builder = Builder()
            .setSession("OmniMonitor Firewall")
            .addAddress("10.0.0.2", 32)
            .addRoute("0.0.0.0", 0)

        blocked.forEach { pkg ->
            try {
                builder.addAllowedApplication(pkg)
            } catch (_: Exception) {
            }
        }

        val tun = builder.establish()
        tunInterface = tun
        _state.update { it.copy(isActive = tun != null) }

        if (tun != null) {
            readerJob = scope.launch {
                readBlockedPackets(tun)
            }
        }
    }

    private suspend fun readBlockedPackets(tun: ParcelFileDescriptor) {
        val input = FileInputStream(tun.fileDescriptor)
        val output = FileOutputStream(tun.fileDescriptor)
        val buffer = ByteArray(32767)
        while (scope.isActive) {
            val len = try {
                input.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (len <= 0) continue
            parseIpv4Packet(buffer, len)?.let { log ->
                if (log.isGamingDomainMatch || log.isTrackerMatch) {
                    DnsNxdomainBuilder.buildNxdomainResponse(buffer, len)?.let { nx ->
                        runCatching { output.write(nx) }
                    }
                }
                _state.update { s ->
                    s.copy(recentLogs = (listOf(log) + s.recentLogs).take(100))
                }
            }
        }
    }

    private fun parseIpv4Packet(data: ByteArray, length: Int): FirewallPacketLog? {
        if (length < 20) return null
        val version = (data[0].toInt() ushr 4) and 0xF
        if (version != 4) return null
        val ihl = (data[0].toInt() and 0xF) * 4
        if (ihl < 20 || length < ihl + 4) return null

        val protoNum = data[9].toInt() and 0xFF
        val proto = when (protoNum) {
            6 -> "TCP"
            17 -> "UDP"
            else -> "IP-$protoNum"
        }
        val destIp = "${data[16].toInt() and 0xFF}.${data[17].toInt() and 0xFF}.${data[18].toInt() and 0xFF}.${data[19].toInt() and 0xFF}"
        val destPort = if (protoNum == 6 || protoNum == 17) {
            ByteBuffer.wrap(data, ihl + 2, 2).short.toInt() and 0xFFFF
        } else 0

        val dnsQuery = if (protoNum == 17 && destPort == 53 && length > ihl + 20) {
            parseDnsQname(data, ihl + 8, length)
        } else null

        return FirewallPacketLog(
            timestampMs = System.currentTimeMillis(),
            protocol = proto,
            destIp = destIp,
            destPort = destPort,
            dnsQuery = dnsQuery,
            isTrackerMatch = DnsBlocklist.isTrackerDomain(dnsQuery),
            isGamingDomainMatch = _state.value.gamingDomainPackEnabled &&
                dnsQuery != null &&
                com.omnimonitor.app.feature.lockout.GamingDomainPack.matchesGamingDomain(dnsQuery) != null
        )
    }

    private fun parseDnsQname(data: ByteArray, udpStart: Int, totalLen: Int): String? {
        return try {
            var pos = udpStart + 12
            val labels = mutableListOf<String>()
            while (pos < totalLen) {
                val labelLen = data[pos].toInt() and 0xFF
                if (labelLen == 0) break
                if (pos + 1 + labelLen > totalLen) return null
                labels += String(data, pos + 1, labelLen, Charsets.US_ASCII)
                pos += 1 + labelLen
            }
            labels.takeIf { it.isNotEmpty() }?.joinToString(".")
        } catch (_: Exception) {
            null
        }
    }

    private fun stopFirewall() {
        readerJob?.cancel()
        tunInterface?.close()
        tunInterface = null
        _state.update { it.copy(isActive = false) }
        stopSelf()
    }

    companion object {
        const val ACTION_START = "com.omnimonitor.app.FIREWALL_START"
        const val ACTION_STOP = "com.omnimonitor.app.FIREWALL_STOP"

        private val _state = MutableStateFlow(FirewallState())
        val state: StateFlow<FirewallState> = _state.asStateFlow()

        fun toggleBlockedPackage(packageName: String) {
            _state.update { current ->
                val updated = if (packageName in current.blockedPackages) {
                    current.blockedPackages - packageName
                } else {
                    current.blockedPackages + packageName
                }
                current.copy(blockedPackages = updated)
            }
        }

        fun setGamingDomainPackEnabled(enabled: Boolean) {
            _state.update { it.copy(gamingDomainPackEnabled = enabled) }
        }
    }
}

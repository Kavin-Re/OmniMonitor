package com.omnimonitor.app.telemetry.firewall

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileDescriptor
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
    val dnsSinkholeMode: Boolean = false,
    val recentLogs: List<FirewallPacketLog> = emptyList()
)

/**
 * Lightweight local VPN firewall that drops traffic for user-selected packages
 * and parses IPv4 TCP/UDP/DNS headers on blocked packets for inspection.
 */
class LocalFirewallVpnService : VpnService() {
    private var tunInterface: ParcelFileDescriptor? = null
    private var wakePipeRead: FileDescriptor? = null
    private var wakePipeWrite: FileDescriptor? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var readerJob: Job? = null
    private var watchJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        watchJob = scope.launch {
            _state
                .map { it.blockedPackages to it.gamingDomainPackEnabled }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (_state.value.isActive) {
                        startOrRebuildTunnel()
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFirewall()
            return START_NOT_STICKY
        }
        startForegroundVpn()
        startOrRebuildTunnel()
        return START_STICKY
    }

    override fun onRevoke() {
        stopFirewall()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopFirewall()
        watchJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundVpn() {
        val channelId = "omnimonitor_vpn"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm?.getNotificationChannel(channelId) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(channelId, "Local Firewall VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("OmniMonitor Local Firewall")
            .setContentText("Filtering selected apps locally")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(4202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(4202, notif)
        }
    }

    private fun closePipe() {
        wakePipeWrite?.let { runCatching { Os.close(it) } }
        wakePipeRead?.let { runCatching { Os.close(it) } }
        wakePipeWrite = null
        wakePipeRead = null
    }

    private fun startOrRebuildTunnel() {
        readerJob?.cancel()
        closePipe()
        tunInterface?.close()
        tunInterface = null
        // Self-exclude OmniMonitor so our own sync/UI traffic never enters the blackhole TUN.
        val blocked = _state.value.blockedPackages - packageName
        val dnsOnly = blocked.isEmpty() && _state.value.dnsSinkholeMode
        if (blocked.isEmpty() && !dnsOnly) {
            _state.update { it.copy(isActive = false) }
            stopSelf()
            return
        }

        val builder = Builder()
            .setSession("OmniMonitor Firewall")
            .addAddress("10.0.0.2", 32)
            .addAddress("fd00:1::2", 128)

        if (dnsOnly) {
            builder.addDnsServer("10.0.0.1")
            builder.addRoute("10.0.0.1", 32)
            builder.addDnsServer("fd00:1::1")
            builder.addRoute("fd00:1::1", 128)
            runCatching { builder.addDisallowedApplication(packageName) }
        } else {
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
            blocked.forEach { pkg ->
                try {
                    builder.addAllowedApplication(pkg)
                } catch (_: Exception) {
                }
            }
        }

        val tun = builder.establish()
        tunInterface = tun
        _state.update { it.copy(isActive = tun != null) }

        if (tun != null) {
            val pipe = runCatching { Os.pipe() }.getOrNull()
            wakePipeRead = pipe?.getOrNull(0)
            wakePipeWrite = pipe?.getOrNull(1)
            readerJob = scope.launch {
                readBlockedPackets(tun)
            }
        }
    }

    private suspend fun readBlockedPackets(tun: ParcelFileDescriptor) {
        val input = FileInputStream(tun.fileDescriptor)
        val output = FileOutputStream(tun.fileDescriptor)
        val buffer = ByteArray(32767)
        val wakeRead = wakePipeRead
        while (scope.isActive) {
            if (wakeRead != null) {
                val pfdTun = StructPollfd().apply {
                    fd = tun.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                val pfdWake = StructPollfd().apply {
                    fd = wakeRead
                    events = OsConstants.POLLIN.toShort()
                }
                val ready = runCatching { Os.poll(arrayOf(pfdTun, pfdWake), -1) }.getOrDefault(-1)
                if (ready <= 0 || (pfdWake.revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP)) != 0) {
                    break
                }
            }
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
                } else if (_state.value.dnsSinkholeMode && log.protocol == "UDP" && log.destPort == 53) {
                    forwardIpv4DnsQuery(buffer, len)?.let { resp ->
                        runCatching { output.write(resp) }
                    }
                }
                _state.update { s ->
                    s.copy(recentLogs = (listOf(log) + s.recentLogs).take(100))
                }
            } ?: parseIpv6Packet(buffer, len)?.let { log ->
                if (log.isGamingDomainMatch || log.isTrackerMatch) {
                    DnsNxdomainBuilder.buildIpv6NxdomainResponse(buffer, len)?.let { nx ->
                        runCatching { output.write(nx) }
                    }
                } else if (_state.value.dnsSinkholeMode && log.protocol == "UDP" && log.destPort == 53) {
                    forwardIpv6DnsQuery(buffer, len)?.let { resp ->
                        runCatching { output.write(resp) }
                    }
                }
                _state.update { s ->
                    s.copy(recentLogs = (listOf(log) + s.recentLogs).take(100))
                }
            }
        }
    }

    private fun forwardIpv4DnsQuery(packet: ByteArray, length: Int): ByteArray? {
        if (length < 28) return null
        val ihl = (packet[0].toInt() and 0xF) * 4
        if (ihl < 20 || length <= ihl + 8) return null
        val dnsPayload = packet.copyOfRange(ihl + 8, length)
        return runCatching {
            java.net.DatagramSocket().use { sock ->
                protect(sock)
                sock.soTimeout = 1500
                val upstream = java.net.InetAddress.getByName("8.8.8.8")
                sock.send(java.net.DatagramPacket(dnsPayload, dnsPayload.size, upstream, 53))
                val recvBuf = ByteArray(1500)
                val recvPkt = java.net.DatagramPacket(recvBuf, recvBuf.size)
                sock.receive(recvPkt)
                val respDns = recvBuf.copyOf(recvPkt.length)
                buildIpv4UdpResponse(packet, ihl, respDns)
            }
        }.getOrNull()
    }

    private fun buildIpv4UdpResponse(req: ByteArray, ihl: Int, dnsPayload: ByteArray): ByteArray {
        val totalLen = 20 + 8 + dnsPayload.size
        val out = ByteArray(totalLen)
        out[0] = 0x45
        out[1] = 0
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[6] = 0x40
        out[8] = 64
        out[9] = 17
        System.arraycopy(req, 16, out, 12, 4) // swap src/dst IP
        System.arraycopy(req, 12, out, 16, 4)
        var sum = 0
        for (i in 0 until 20 step 2) {
            if (i == 10) continue
            sum += ((out[i].toInt() and 0xFF) shl 8) or (out[i + 1].toInt() and 0xFF)
        }
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        val csum = sum.inv() and 0xFFFF
        out[10] = ((csum ushr 8) and 0xFF).toByte()
        out[11] = (csum and 0xFF).toByte()
        out[20] = req[ihl + 2]; out[21] = req[ihl + 3] // swap src/dst ports
        out[22] = req[ihl]; out[23] = req[ihl + 1]
        val udpLen = 8 + dnsPayload.size
        out[24] = ((udpLen ushr 8) and 0xFF).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        System.arraycopy(dnsPayload, 0, out, 28, dnsPayload.size)
        return out
    }

    private fun forwardIpv6DnsQuery(packet: ByteArray, length: Int): ByteArray? {
        if (length < 48) return null
        val nextHdr = packet[6].toInt() and 0xFF
        if (nextHdr != 17) return null
        val dnsPayload = packet.copyOfRange(48, length)
        return runCatching {
            java.net.DatagramSocket().use { sock ->
                protect(sock)
                sock.soTimeout = 1500
                val upstream = java.net.InetAddress.getByName("8.8.8.8")
                sock.send(java.net.DatagramPacket(dnsPayload, dnsPayload.size, upstream, 53))
                val recvBuf = ByteArray(1500)
                val recvPkt = java.net.DatagramPacket(recvBuf, recvBuf.size)
                sock.receive(recvPkt)
                val respDns = recvBuf.copyOf(recvPkt.length)
                buildIpv6UdpResponse(packet, respDns)
            }
        }.getOrNull()
    }

    private fun buildIpv6UdpResponse(req: ByteArray, dnsPayload: ByteArray): ByteArray {
        val udpLen = 8 + dnsPayload.size
        val out = ByteArray(40 + udpLen)
        out[0] = 0x60
        out[4] = ((udpLen ushr 8) and 0xFF).toByte()
        out[5] = (udpLen and 0xFF).toByte()
        out[6] = 17 // UDP
        out[7] = 64 // Hop limit
        System.arraycopy(req, 24, out, 8, 16) // swap src/dst IPv6
        System.arraycopy(req, 8, out, 24, 16)
        out[40] = req[42]; out[41] = req[43] // swap src/dst ports
        out[42] = req[40]; out[43] = req[41]
        out[44] = ((udpLen ushr 8) and 0xFF).toByte()
        out[45] = (udpLen and 0xFF).toByte()
        System.arraycopy(dnsPayload, 0, out, 48, dnsPayload.size)

        // Mandatory IPv6 UDP checksum (RFC 2460)
        var sum = 0L
        for (i in 8 until 40 step 2) {
            sum += ((out[i].toInt() and 0xFF) shl 8) or (out[i + 1].toInt() and 0xFF)
        }
        sum += udpLen.toLong()
        sum += 17L
        var idx = 40
        while (idx + 1 < out.size) {
            if (idx != 46) {
                sum += ((out[idx].toInt() and 0xFF) shl 8) or (out[idx + 1].toInt() and 0xFF)
            }
            idx += 2
        }
        if (idx < out.size) sum += (out[idx].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        val csum = (sum.inv().toInt() and 0xFFFF).let { if (it == 0) 0xFFFF else it }
        out[46] = ((csum ushr 8) and 0xFF).toByte()
        out[47] = (csum and 0xFF).toByte()
        return out
    }

    private fun parseIpv6Packet(data: ByteArray, length: Int): FirewallPacketLog? {
        if (length < 44) return null
        val version = (data[0].toInt() ushr 4) and 0xF
        if (version != 6) return null
        val nextHdr = data[6].toInt() and 0xFF
        val proto = when (nextHdr) {
            6 -> "TCP"
            17 -> "UDP"
            else -> "IPv6-$nextHdr"
        }
        val destPort = if (nextHdr == 6 || nextHdr == 17) {
            ByteBuffer.wrap(data, 42, 2).short.toInt() and 0xFFFF
        } else 0
        val dnsQuery = if (nextHdr == 17 && destPort == 53 && length > 60) {
            parseDnsQname(data, 48, length)
        } else null
        return FirewallPacketLog(
            timestampMs = System.currentTimeMillis(),
            protocol = proto,
            destIp = "IPv6",
            destPort = destPort,
            dnsQuery = dnsQuery,
            isTrackerMatch = DnsBlocklist.isTrackerDomain(dnsQuery),
            isGamingDomainMatch = _state.value.gamingDomainPackEnabled &&
                dnsQuery != null &&
                com.omnimonitor.app.core.dns.DnsDomainRuleRegistry.customDomainMatcher?.invoke(dnsQuery) == true
        )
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
                com.omnimonitor.app.core.dns.DnsDomainRuleRegistry.customDomainMatcher?.invoke(dnsQuery) == true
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
        val jobToJoin = readerJob
        readerJob = null
        wakePipeWrite?.let { w ->
            runCatching { Os.write(w, byteArrayOf(1), 0, 1) }
        }
        jobToJoin?.cancel()
        if (jobToJoin != null) {
            runCatching { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(500L) { jobToJoin.join() } } }
        }
        closePipe()
        tunInterface?.close()
        tunInterface = null
        _state.update { it.copy(isActive = false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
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

        fun setDnsSinkholeMode(enabled: Boolean) {
            _state.update { it.copy(dnsSinkholeMode = enabled) }
        }
    }
}

package com.omnimonitor.app.telemetry.firewall

import java.nio.ByteBuffer

/** What happens to a packet from the tunnel. */
internal enum class DnsVerdict {
    REFUSE, FORWARD, DROP;

    companion object {
        /** [dropAll] is set while apps are blocked. The tunnel then carries only their traffic, and nothing leaves it. */
        fun of(log: FirewallPacketLog, blockTrackers: Boolean, dropAll: Boolean): DnsVerdict = when {
            log.protocol != "UDP" || log.destPort != 53 -> DROP
            log.isGamingDomainMatch || (log.isTrackerMatch && blockTrackers) -> REFUSE
            dropAll -> DROP
            else -> FORWARD
        }
    }
}

/** Reads the packets that arrive on the tunnel, and wraps DNS answers into packets for the way back. */
internal object DnsPackets {
    /** [isBlocked] decides about the queried name. */
    fun parse(data: ByteArray, length: Int, isBlocked: (String) -> Boolean): FirewallPacketLog? =
        parseIpv4Packet(data, length, isBlocked) ?: parseIpv6Packet(data, length, isBlocked)

    fun isIpv6(packet: ByteArray): Boolean = packet.isNotEmpty() && (packet[0].toInt() ushr 4) and 0xF == 6

    private fun dnsOffset(packet: ByteArray): Int = if (isIpv6(packet)) 48 else (packet[0].toInt() and 0xF) * 4 + 8

    /** The DNS message inside a UDP packet, or null when it is too short to be one. */
    fun dnsPayload(packet: ByteArray, length: Int): ByteArray? {
        val offset = dnsOffset(packet)
        return if (length >= offset + 12) packet.copyOfRange(offset, length) else null
    }

    fun answer(request: ByteArray, dnsPayload: ByteArray): ByteArray =
        if (isIpv6(request)) buildIpv6UdpResponse(request, dnsPayload)
        else buildIpv4UdpResponse(request, (request[0].toInt() and 0xF) * 4, dnsPayload)

    fun nxdomain(request: ByteArray, length: Int): ByteArray? =
        if (isIpv6(request)) DnsNxdomainBuilder.buildIpv6NxdomainResponse(request, length)
        else DnsNxdomainBuilder.buildNxdomainResponse(request, length)

    fun buildIpv4UdpResponse(req: ByteArray, ihl: Int, dnsPayload: ByteArray): ByteArray {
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

    fun buildIpv6UdpResponse(req: ByteArray, dnsPayload: ByteArray): ByteArray {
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

        val csum = DnsNxdomainBuilder.ipv6UdpChecksum(out)
        out[46] = ((csum ushr 8) and 0xFF).toByte()
        out[47] = (csum and 0xFF).toByte()
        return out
    }

    fun parseIpv6Packet(data: ByteArray, length: Int, isBlocked: (String) -> Boolean): FirewallPacketLog? {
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
            isGamingDomainMatch = dnsQuery != null && isBlocked(dnsQuery)
        )
    }

    fun parseIpv4Packet(data: ByteArray, length: Int, isBlocked: (String) -> Boolean): FirewallPacketLog? {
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
            isGamingDomainMatch = dnsQuery != null && isBlocked(dnsQuery)
        )
    }

    fun parseDnsQname(data: ByteArray, udpStart: Int, totalLen: Int): String? {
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
}

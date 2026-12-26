package com.omnimonitor.app.telemetry.firewall

import java.nio.ByteBuffer

object DnsNxdomainBuilder {
    /**
     * Synthesizes a valid IPv4 + UDP + DNS NXDOMAIN (RCODE=3) response packet
     * from an incoming IPv4 UDP port-53 DNS query packet.
     */
    fun buildNxdomainResponse(queryPacket: ByteArray, length: Int): ByteArray? {
        if (length < 28) return null
        val version = (queryPacket[0].toInt() shr 4) and 0x0F
        val ihl = (queryPacket[0].toInt() and 0x0F) * 4
        if (version != 4 || ihl < 20 || length < ihl + 20) return null
        if ((queryPacket[9].toInt() and 0xFF) != 17) return null // must be UDP
        val destPort = ((queryPacket[ihl + 2].toInt() and 0xFF) shl 8) or (queryPacket[ihl + 3].toInt() and 0xFF)
        if (destPort != 53) return null // must be DNS port 53

        val dnsOffset = ihl + 8
        val dnsLen = length - dnsOffset
        if (dnsLen < 12) return null

        // Locate end of Question section so any trailing EDNS0/OPT RRs are cleanly stripped.
        val qdCount = ((queryPacket[dnsOffset + 4].toInt() and 0xFF) shl 8) or (queryPacket[dnsOffset + 5].toInt() and 0xFF)
        var pos = dnsOffset + 12
        for (q in 0 until qdCount.coerceAtMost(8)) {
            while (pos < length) {
                val labelLen = queryPacket[pos].toInt() and 0xFF
                if (labelLen == 0) {
                    pos += 1
                    break
                }
                if ((labelLen and 0xC0) == 0xC0) {
                    pos += 2
                    break
                }
                pos += 1 + labelLen
            }
            pos += 4 // QTYPE + QCLASS
            if (pos > length) return null
        }
        val trimmedLen = if (qdCount > 0 && pos in (dnsOffset + 12)..length) pos else length

        val response = queryPacket.copyOf(trimmedLen)

        // Swap IPv4 src (12..15) and dst (16..19)
        for (i in 0 until 4) {
            val tmp = response[12 + i]
            response[12 + i] = response[16 + i]
            response[16 + i] = tmp
        }

        // Swap UDP srcPort (ihl..ihl+1) and dstPort (ihl+2..ihl+3)
        for (i in 0 until 2) {
            val tmp = response[ihl + i]
            response[ihl + i] = response[ihl + 2 + i]
            response[ihl + 2 + i] = tmp
        }
        // Update IPv4 Total Length (bytes 2..3) and UDP Length (bytes ihl+4..ihl+5)
        ByteBuffer.wrap(response, 2, 2).putShort(trimmedLen.toShort())
        val udpLen = trimmedLen - ihl
        ByteBuffer.wrap(response, ihl + 4, 2).putShort(udpLen.toShort())
        // Zero UDP checksum (optional in IPv4)
        response[ihl + 6] = 0
        response[ihl + 7] = 0

        // Set DNS flags: QR=1 (response), preserve RD, set RA=1, RCODE=3 (NXDOMAIN)
        val reqFlagsHi = response[dnsOffset + 2].toInt() and 0xFF
        val rd = reqFlagsHi and 0x01
        response[dnsOffset + 2] = (0x80 or rd).toByte()
        response[dnsOffset + 3] = 0x83.toByte() // RA=1, RCODE=3
        // ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
        for (i in 6 until 12) {
            response[dnsOffset + i] = 0
        }

        // Recompute IPv4 header checksum (bytes 10..11)
        response[10] = 0
        response[11] = 0
        val ipChecksum = ipv4Checksum(response, ihl)
        ByteBuffer.wrap(response, 10, 2).putShort(ipChecksum.toShort())

        return response
    }

    fun ipv4Checksum(header: ByteArray, ihl: Int): Int {
        var sum = 0
        var i = 0
        while (i < ihl) {
            val word = ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while ((sum shr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        return sum.inv() and 0xFFFF
    }
}

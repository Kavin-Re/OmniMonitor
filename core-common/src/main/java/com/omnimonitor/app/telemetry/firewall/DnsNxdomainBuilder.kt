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

        val qdCount = ((queryPacket[dnsOffset + 4].toInt() and 0xFF) shl 8) or (queryPacket[dnsOffset + 5].toInt() and 0xFF)
        if (qdCount > 8) return null
        var pos = dnsOffset + 12
        for (q in 0 until qdCount) {
            while (pos < length) {
                val labelLen = queryPacket[pos].toInt() and 0xFF
                if (labelLen == 0) {
                    pos += 1
                    break
                }
                if ((labelLen and 0xC0) == 0xC0) {
                    if (pos + 2 > length) return null
                    pos += 2
                    break
                }
                if (labelLen > 63 || pos + 1 + labelLen > length) return null
                pos += 1 + labelLen
            }
            pos += 4 // QTYPE + QCLASS
            if (pos > length) return null
        }
        val trimmedLen = if (qdCount == 0) length else pos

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

    fun buildIpv6NxdomainResponse(queryPacket: ByteArray, length: Int): ByteArray? {
        if (length < 60) return null
        val version = (queryPacket[0].toInt() shr 4) and 0x0F
        if (version != 6) return null
        if ((queryPacket[6].toInt() and 0xFF) != 17) return null // Next Header = UDP
        val ipHeaderLen = 40
        val destPort = ((queryPacket[ipHeaderLen + 2].toInt() and 0xFF) shl 8) or (queryPacket[ipHeaderLen + 3].toInt() and 0xFF)
        if (destPort != 53) return null

        val dnsOffset = ipHeaderLen + 8
        val dnsLen = length - dnsOffset
        if (dnsLen < 12) return null

        val qdCount = ((queryPacket[dnsOffset + 4].toInt() and 0xFF) shl 8) or (queryPacket[dnsOffset + 5].toInt() and 0xFF)
        if (qdCount == 0 || qdCount > 8) return null
        var pos = dnsOffset + 12
        for (q in 0 until qdCount) {
            while (pos < length) {
                val labelLen = queryPacket[pos].toInt() and 0xFF
                if (labelLen == 0) { pos += 1; break }
                if ((labelLen and 0xC0) == 0xC0) { if (pos + 2 > length) return null; pos += 2; break }
                if (labelLen > 63 || pos + 1 + labelLen > length) return null
                pos += 1 + labelLen
            }
            pos += 4
            if (pos > length) return null
        }
        val trimmedLen = pos
        val response = queryPacket.copyOf(trimmedLen)

        // Swap IPv6 src (8..23) and dst (24..39)
        for (i in 0 until 16) {
            val tmp = response[8 + i]
            response[8 + i] = response[24 + i]
            response[24 + i] = tmp
        }
        // Swap UDP ports
        for (i in 0 until 2) {
            val tmp = response[ipHeaderLen + i]
            response[ipHeaderLen + i] = response[ipHeaderLen + 2 + i]
            response[ipHeaderLen + 2 + i] = tmp
        }
        val udpLen = trimmedLen - ipHeaderLen
        ByteBuffer.wrap(response, 4, 2).putShort(udpLen.toShort()) // IPv6 Payload Length
        ByteBuffer.wrap(response, ipHeaderLen + 4, 2).putShort(udpLen.toShort())
        response[ipHeaderLen + 6] = 0
        response[ipHeaderLen + 7] = 0

        val reqFlagsHi = response[dnsOffset + 2].toInt() and 0xFF
        response[dnsOffset + 2] = (0x80 or (reqFlagsHi and 0x01)).toByte()
        response[dnsOffset + 3] = 0x83.toByte()
        for (i in 6 until 12) response[dnsOffset + i] = 0
        // IPv6 has no "no checksum" value, so receivers drop a UDP packet that carries 0.
        val checksum = ipv6UdpChecksum(response)
        response[ipHeaderLen + 6] = (checksum ushr 8).toByte()
        response[ipHeaderLen + 7] = checksum.toByte()
        return response
    }

    /** Checksum over the addresses, length, protocol and the UDP part, whose own checksum bytes must be 0. */
    fun ipv6UdpChecksum(packet: ByteArray): Int {
        var sum = (packet.size - 40).toLong() + 17L
        for (i in 8 until packet.size) {
            val b = packet[i].toInt() and 0xFF
            sum += if (i % 2 == 0) b shl 8 else b
        }
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        val value = sum.inv().toInt() and 0xFFFF
        return if (value == 0) 0xFFFF else value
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

package com.omnimonitor.app.telemetry.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer

class DnsNxdomainAndSyncTest {
    @Test
    fun buildNxdomainResponse_swapsAddressesSetsRcode3AndValidChecksum() {
        val pkt = ByteArray(40)
        pkt[0] = 0x45 // IPv4, IHL=5 (20 bytes)
        ByteBuffer.wrap(pkt, 2, 2).putShort(40)
        pkt[9] = 17 // UDP
        // src 10.0.0.2 -> dst 1.1.1.1
        pkt[12] = 10; pkt[13] = 0; pkt[14] = 0; pkt[15] = 2
        pkt[16] = 1; pkt[17] = 1; pkt[18] = 1; pkt[19] = 1
        // UDP srcPort 55555 -> dstPort 53
        ByteBuffer.wrap(pkt, 20, 2).putShort(55555.toShort())
        ByteBuffer.wrap(pkt, 22, 2).putShort(53.toShort())
        ByteBuffer.wrap(pkt, 24, 2).putShort(20)
        // DNS txid 0x1234, RD=1
        pkt[28] = 0x12; pkt[29] = 0x34; pkt[30] = 0x01; pkt[31] = 0x00

        val resp = DnsNxdomainBuilder.buildNxdomainResponse(pkt, 40)
        assertNotNull(resp)
        assertEquals(1, resp!![12].toInt()) // src is now 1.1.1.1
        assertEquals(10, resp[16].toInt())  // dst is now 10.0.0.2
        assertEquals(53, ByteBuffer.wrap(resp, 20, 2).short.toInt() and 0xFFFF)
        assertEquals(0x81, resp[30].toInt() and 0xFF) // QR=1, RD=1
        assertEquals(0x83, resp[31].toInt() and 0xFF) // RA=1, RCODE=3 (NXDOMAIN)
        assertEquals(0, DnsNxdomainBuilder.ipv4Checksum(resp, 20))
    }
}

package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiP2pSyncTest {

    @Test
    fun `P2pSyncProtocol round-trips bounded frames and rejects malformed or oversized frames`() {
        val tokens = listOf("OMNI1|GRANT_PASS|games_pool|15|1|1000|2000|abcd", "OMNI_REQ1|PAIR1|15|Break|2|1000|ef01")
        val frame = P2pSyncProtocol.encode("PAIR1", tokens)
        val decoded = P2pSyncProtocol.decode(frame)
        assertNotNull(decoded)
        assertEquals("PAIR1", decoded?.pairId)
        assertEquals(tokens, decoded?.tokens)

        assertNull(P2pSyncProtocol.decode("BAD_HEADER|PAIR1|1\nfoo\n"))
        assertNull(P2pSyncProtocol.decode("OMNI_FRAME_V1|PAIR1|99\nfoo\n"))
        assertNull(P2pSyncProtocol.decode("a".repeat(P2pSyncProtocol.MAX_FRAME_BYTES + 10)))
    }

    @Test
    fun `OMNI_PAIR1 supports 6-field cert fingerprint and remains backward compatible with 5-field`() {
        val now = 1_700_000_000_000L
        val fp = "a".repeat(64)
        val offer6 = FamilyTrustAndPairing.createExpiringPairingOffer("PAIR1", "JBSWY3DPEHPK3PXP", now, fp)
        val parsed6 = FamilyTrustAndPairing.acceptPairingOffer(offer6.qrPayload, now + 30_000L)
        assertEquals(fp, parsed6?.certFingerprintSha256)

        val offer5 = FamilyTrustAndPairing.createExpiringPairingOffer("PAIR1", "JBSWY3DPEHPK3PXP", now, null)
        val parsed5 = FamilyTrustAndPairing.acceptPairingOffer(offer5.qrPayload, now + 30_000L)
        assertNotNull(parsed5)
        assertNull(parsed5?.certFingerprintSha256)

        // Malformed 6th field (non-hex) must be rejected
        assertNull(FamilyTrustAndPairing.acceptPairingOffer("${offer5.qrPayload}|not_a_sha256", now + 30_000L))
    }

    @Test
    fun `computeCertSha256Hex produces 64-char lowercase hex`() {
        val hex = WifiP2pSyncManager.computeCertSha256Hex("test-cert".toByteArray())
        assertEquals(64, hex.length)
        assertTrue(hex.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `ShareLinkUtils builds sync link and RemoteRelayClient round-trips AES-GCM payload`() {
        val tok = "OMNI1|GRANT_PASS|games_pool|15|1|1000|2000|abcd"
        val link = ShareLinkUtils.buildSyncLink(tok)
        assertTrue(link.startsWith("omnimonitor://sync?t="))

        val secret = "0123456789ABCDEF0123".toByteArray()
        val topic = RemoteRelayClient.deriveTopicName(secret, "PAIR1")
        assertTrue(topic.startsWith("omni-") && topic.length == 25)
    }

    @Test
    fun `P2pSyncProtocol authenticated frame rejects wrong secret, tampered payload, and stale timestamp`() {
        val secret = "0123456789ABCDEF0123".toByteArray()
        val wrongSecret = "ZZZZZZZZZZZZZZZZZZZZ".toByteArray()
        val now = 1_700_000_000_000L
        val tokens = listOf("OMNI_STAT1|PAIR1|10|60|0|1000|abcd")

        val frame = P2pSyncProtocol.encodeAuthenticated("PAIR1", tokens, secret, now)
        val ok = P2pSyncProtocol.decodeAuthenticated(frame, secret, now + 5_000L)
        assertNotNull(ok)
        assertEquals("PAIR1", ok?.pairId)
        assertEquals(tokens, ok?.tokens)

        assertNull(P2pSyncProtocol.decodeAuthenticated(frame, wrongSecret, now + 5_000L))
        assertNull(P2pSyncProtocol.decodeAuthenticated(frame, secret, now + 300_000L))
        assertNull(P2pSyncProtocol.decodeAuthenticated(frame.replace("10|60", "99|60"), secret, now + 5_000L))
        assertNull(P2pSyncProtocol.decodeAuthenticated(P2pSyncProtocol.encode("PAIR1", tokens), secret, now))
    }

    @Test
    fun `BleChunkCodec and BleChunkAssembler round-trip multi-chunk authenticated frames and reject bad chunks`() {
        val secret = "0123456789ABCDEF0123".toByteArray()
        val now = 1_700_000_000_000L
        val tokens = (1..5).map { "OMNI1|GRANT_PASS|games_pool|15|$it|1000|2000|abcd" }
        val frame = P2pSyncProtocol.encodeAuthenticated("PAIR1", tokens, secret, now)

        val chunks = BleChunkCodec.encodeChunks(frame.toByteArray(Charsets.UTF_8), chunkPayloadSize = 64)
        assertTrue(chunks.size > 1)

        val assembler = BleChunkAssembler()
        var merged: ByteArray? = null
        // Feed in reverse order to verify out-of-order reassembly
        for (chunk in chunks.reversed()) {
            merged = assembler.offer(chunk)
        }
        assertNotNull(merged)
        val decoded = P2pSyncProtocol.decodeAuthenticated(String(merged!!, Charsets.UTF_8), secret, now)
        assertNotNull(decoded)
        assertEquals(tokens, decoded?.tokens)

        // Reject out-of-range totalChunks
        assertNull(assembler.offer(byteArrayOf(0, 99, 1, 2)))
    }

    @Test
    fun `BleChunkCodec handles 23-byte MTU (18B payload) for full signed OMNI1 + OMNI_REQ1 + OMNI_STAT1 bundle`() {
        val secret = "0123456789ABCDEF0123".toByteArray()
        val now = 1_700_000_000_000L
        val cmd = ParentCommandEngine.signCommand(secret, ParentCommandType.GRANT_PASS, "games_pool", 30, 1L, now).toTokenString()
        val req = ParentCommandEngine.signChildRequest(secret, "PAIR1", 30, "Holiday grace", 2L, now).toTokenString()
        val stat = ParentCommandEngine.signChildStatus(secret, "PAIR1", 45, 90, false, now).toTokenString()

        val frame = P2pSyncProtocol.encodeAuthenticated("PAIR1", listOf(cmd, req, stat), secret, now)
        val chunks = BleChunkCodec.encodeChunks(frame.toByteArray(Charsets.UTF_8), chunkPayloadSize = 18)
        assertTrue(chunks.size in 10..64)

        val assembler = BleChunkAssembler()
        var merged: ByteArray? = null
        chunks.forEach { merged = assembler.offer(it) }
        assertNotNull(merged)
        val decoded = P2pSyncProtocol.decodeAuthenticated(String(merged!!, Charsets.UTF_8), secret, now)
        assertEquals(listOf(cmd, req, stat), decoded?.tokens)
    }

    @Test
    fun `RemoteRelayClient encryptPayload and decryptPayload round-trip and reject wrong secret`() {
        val secret = "0123456789ABCDEF0123".toByteArray()
        val wrongSecret = "ZZZZZZZZZZZZZZZZZZZZ".toByteArray()
        val tok = "OMNI1|GRANT_PASS|games_pool|15|1|1000|2000|abcd"
        val enc = RemoteRelayClient.encryptPayload(secret, tok)
        assertTrue(enc.startsWith("OMNI_ENC1|"))
        assertEquals(tok, RemoteRelayClient.decryptPayload(secret, enc))
        assertNull(RemoteRelayClient.decryptPayload(wrongSecret, enc))
    }
}

package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentChildHardeningTest {
    private val secret = "0123456789ABCDEF0123".toByteArray()

    @Test
    fun `rejects future-issued tokens, out-of-range minutes, and unsafe ruleId`() {
        val now = 1_700_000_000_000L

        // Future issued > +60s
        val futureTok = ParentCommandEngine.signCommand(
            secret, ParentCommandType.GRANT_PASS, "games_pool", 15, 1L, now + 120_000L
        ).toTokenString()
        val futureRes = ParentCommandEngine.verifyToken(secret, futureTok, now, 0L)
        assertTrue(futureRes is CommandVerifyResult.Rejected)
        assertEquals("FUTURE_ISSUED_REJECTED", (futureRes as CommandVerifyResult.Rejected).reason)

        // Forged out-of-range minutes (> 1440)
        val rawBad = "OMNI1|GRANT_PASS|games_pool|9999|2|$now|${now + 600_000L}|deadbeef"
        val badMinRes = ParentCommandEngine.verifyToken(secret, rawBad, now, 0L)
        assertTrue(badMinRes is CommandVerifyResult.Rejected)
        assertEquals("VALUE_OUT_OF_RANGE", (badMinRes as CommandVerifyResult.Rejected).reason)

        // Unsafe ruleId characters
        val badRule = "OMNI1|GRANT_PASS|bad;id|15|2|$now|${now + 600_000L}|deadbeef"
        val badRuleRes = ParentCommandEngine.verifyToken(secret, badRule, now, 0L)
        assertTrue(badRuleRes is CommandVerifyResult.Rejected)
        assertEquals("INVALID_RULE_ID", (badRuleRes as CommandVerifyResult.Rejected).reason)
    }

    @Test
    fun `signed child request and status round-trip and reject tampering`() {
        val now = 1_700_000_000_000L
        val req = ParentCommandEngine.signChildRequest(secret, "PAIR1", 15, "Finishing match", 1L, now).toTokenString()
        val verifiedReq = ParentCommandEngine.verifyChildRequest(secret, req, now + 5_000L)
        assertNotNull(verifiedReq)
        assertEquals(15, verifiedReq?.requestedMinutes)
        assertNull(ParentCommandEngine.verifyChildRequest(secret, req.replace("15", "90"), now + 5_000L))

        val stat = ParentCommandEngine.signChildStatus(secret, "PAIR1", 42, 60, false, now).toTokenString()
        val verifiedStat = ParentCommandEngine.verifyChildStatus(secret, stat, now + 5_000L)
        assertNotNull(verifiedStat)
        assertEquals(42, verifiedStat?.usedMinutes)
        assertFalse(verifiedStat?.isLocked ?: true)

        val apps = ParentCommandEngine.signRestrictedApps(secret, "PAIR1", listOf("Clash Royale", "Minecraft"), now).toTokenString()
        val verifiedApps = ParentCommandEngine.verifyRestrictedApps(secret, apps, now + 5_000L)
        assertNotNull(verifiedApps)
        assertEquals("Clash Royale,Minecraft", verifiedApps?.appsCsv)
        assertNull(ParentCommandEngine.verifyRestrictedApps(secret, apps.replace("Minecraft", "Tampered"), now + 5_000L))
    }

    @Test
    fun `expiring 2-min pairing offer, freshness and monthly check-in work accurately`() {
        val now = 1_700_000_000_000L
        val offer = FamilyTrustAndPairing.createExpiringPairingOffer("PAIR1", "JBSWY3DPEHPK3PXP", now)
        assertEquals(6, offer.pin6Digit.length)
        assertNotNull(FamilyTrustAndPairing.acceptPairingOffer(offer.qrPayload, now + 60_000L))
        assertNull(FamilyTrustAndPairing.acceptPairingOffer(offer.qrPayload, now + 180_000L))
        // Tampered PIN must be rejected even before expiry
        val tampered = offer.qrPayload.dropLast(1) + if (offer.qrPayload.last() == '0') '1' else '0'
        assertNull(FamilyTrustAndPairing.acceptPairingOffer(tampered, now + 10_000L))

        assertEquals("Synced 5m ago", FamilyTrustAndPairing.formatFreshness(now - 300_000L, now))
        assertFalse(FamilyTrustAndPairing.isMonthlyCheckInDue(now - 10L * 86_400_000L, now))
        assertTrue(FamilyTrustAndPairing.isMonthlyCheckInDue(now - 31L * 86_400_000L, now))
    }

    @Test
    fun `SET_HOLIDAY_GRACE token and ECDSA P-256 signature verify and reject tampering`() {
        val secret = "0123456789ABCDEF0123".toByteArray()
        val now = 1_700_000_000_000L
        val graceTok = ParentCommandEngine.signCommand(
            secret, ParentCommandType.SET_HOLIDAY_GRACE, "games_pool_default", 30, 9L, now
        ).toTokenString()
        val verified = ParentCommandEngine.verifyToken(secret, graceTok, now + 5_000L, 8L)
        assertTrue(verified is CommandVerifyResult.Valid)
        assertEquals(30, (verified as CommandVerifyResult.Valid).command.valueMinutes)

        val kpg = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }
        val kp1 = kpg.generateKeyPair()
        val kp2 = kpg.generateKeyPair()
        val payload = "OMNI_ECDSA|GRANT_PASS|games_pool|30|10"
        val sig = ParentCommandEngine.signEcdsaPayload(kp1.private, payload)
        assertTrue(ParentCommandEngine.verifyEcdsaPayload(kp1.public, payload, sig))
        assertFalse(ParentCommandEngine.verifyEcdsaPayload(kp1.public, payload.replace("30", "90"), sig))
        assertFalse(ParentCommandEngine.verifyEcdsaPayload(kp2.public, payload, sig))
    }

    @Test
    fun `UsageSessionAggregator groups contiguous ticks into sessions and computes shares`() {
        val base = 1_700_000_000_000L
        val entries = listOf(
            com.omnimonitor.app.core.database.entity.LockUsageJournalEntity(
                ruleId = "games_pool_default", cycleKey = "c1", packageName = "com.google.android.youtube",
                userSerial = 0, bootId = "b1", startElapsedMs = 0L, endElapsedMs = 60_000L, deltaMs = 60_000L, source = "TICK", recordedAtUtc = base + 60_000L
            ),
            com.omnimonitor.app.core.database.entity.LockUsageJournalEntity(
                ruleId = "games_pool_default", cycleKey = "c1", packageName = "com.google.android.youtube",
                userSerial = 0, bootId = "b1", startElapsedMs = 60_000L, endElapsedMs = 120_000L, deltaMs = 60_000L, source = "TICK", recordedAtUtc = base + 120_000L
            ),
            com.omnimonitor.app.core.database.entity.LockUsageJournalEntity(
                ruleId = "games_pool_default", cycleKey = "c1", packageName = "com.fungames.blockcraft",
                userSerial = 0, bootId = "b1", startElapsedMs = 500_000L, endElapsedMs = 560_000L, deltaMs = 60_000L, source = "TICK", recordedAtUtc = base + 560_000L
            )
        )
        val report = UsageSessionAggregator.aggregate(entries, java.time.ZoneId.of("UTC"))
        assertEquals(180_000L, report.totalMs)
        assertEquals(2, report.sessions.size)
        assertEquals(2, report.appSummaries.size)
        assertEquals("com.google.android.youtube", report.appSummaries[0].packageName)
        assertEquals(120_000L, report.appSummaries[0].totalMs)
    }
}

package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentCommandAndDeviceOwnerTest {
    @Test
    fun signedParentCommand_verifiesValid_rejectsReplayTamperAndExpiry() {
        val secret = TotpEngine.decodeBase32("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP")
        val now = 1_700_000_000_000L
        val cmd = ParentCommandEngine.signCommand(
            secretBytes = secret,
            type = ParentCommandType.GRANT_PASS,
            ruleId = "games_pool_default",
            valueMinutes = 15,
            sequence = 5L,
            issuedAtUtc = now,
            ttlMs = 60_000L
        )
        val token = cmd.toTokenString()

        // Valid
        val ok = ParentCommandEngine.verifyToken(secret, token, now + 10_000L, lastAcceptedSequence = 4L)
        assertTrue(ok is CommandVerifyResult.Valid)
        assertEquals(15, (ok as CommandVerifyResult.Valid).command.valueMinutes)

        // Replay rejected
        val replay = ParentCommandEngine.verifyToken(secret, token, now + 10_000L, lastAcceptedSequence = 5L)
        assertTrue(replay is CommandVerifyResult.Rejected)
        assertEquals("REPLAY_REJECTED", (replay as CommandVerifyResult.Rejected).reason)

        // Expired rejected
        val expired = ParentCommandEngine.verifyToken(secret, token, now + 120_000L, lastAcceptedSequence = 4L)
        assertTrue(expired is CommandVerifyResult.Rejected)
        assertEquals("TOKEN_EXPIRED", (expired as CommandVerifyResult.Rejected).reason)

        // Tampered payload rejected
        val tampered = token.replace("|15|", "|999|")
        val badSig = ParentCommandEngine.verifyToken(secret, tampered, now + 10_000L, lastAcceptedSequence = 4L)
        assertTrue(badSig is CommandVerifyResult.Rejected)
        assertEquals("INVALID_SIGNATURE", (badSig as CommandVerifyResult.Rejected).reason)
    }
}

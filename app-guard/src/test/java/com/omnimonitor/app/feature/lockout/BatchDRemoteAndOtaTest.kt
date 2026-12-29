package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchDRemoteAndOtaTest {

    @Test
    fun parentCommandEngine_supportsSetRoleChildAndOtaUpdate() {
        val secret = ByteArray(20) { (it + 3).toByte() }
        val nowUtc = 1_700_000_000_000L
        val cmd = ParentCommandEngine.signCommand(
            secretBytes = secret,
            type = ParentCommandType.SET_ROLE_CHILD,
            ruleId = "games_pool",
            valueMinutes = 0,
            sequence = 5L,
            issuedAtUtc = nowUtc
        )
        val res = ParentCommandEngine.verifyToken(secret, cmd.toTokenString(), nowUtc + 1000L, 4L)
        assertTrue(res is CommandVerifyResult.Valid)

        val otaCmd = ParentCommandEngine.signCommand(
            secretBytes = secret,
            type = ParentCommandType.OTA_UPDATE,
            ruleId = "ota_v2",
            valueMinutes = 2,
            sequence = 6L,
            issuedAtUtc = nowUtc
        )
        val otaRes = ParentCommandEngine.verifyToken(secret, otaCmd.toTokenString(), nowUtc + 1000L, 5L)
        assertTrue(otaRes is CommandVerifyResult.Valid)
    }
}

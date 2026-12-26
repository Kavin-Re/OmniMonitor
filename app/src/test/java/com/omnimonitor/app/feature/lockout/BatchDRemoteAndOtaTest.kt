package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.web.WebCompanionServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchDRemoteAndOtaTest {

    @Test
    fun webCompanion_tailscaleCgnatValidation() {
        assertTrue(WebCompanionServer.isTailscaleCgnatIp("100.64.0.1"))
        assertTrue(WebCompanionServer.isTailscaleCgnatIp("100.127.255.254"))
        assertFalse(WebCompanionServer.isTailscaleCgnatIp("100.63.0.1"))
        assertFalse(WebCompanionServer.isTailscaleCgnatIp("192.168.1.50"))
        assertTrue(
            WebCompanionServer.isAllowedHostAndOrigin(
                "100.100.10.2:8765",
                "http://100.100.10.2:8765",
                8765,
                "100.100.10.2"
            )
        )
    }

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

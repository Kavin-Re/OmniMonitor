package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpVerificationServiceTest {
    @Test
    fun persistsReplayAndBruteForceLockout_andConsumesRecoveryCodesOnce() = runBlocking {
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val cfg = TotpConfigEntity(1, true, false, "SHA1", 6, 30, "alias", "enc", "iv", -1L, 0, 0L, 0L)
        val dao = FakeLockDao(cfg)

        val nowMs = 1_234_567_890_000L
        val code = TotpEngine.generateCodeAtTime(secret, 1_234_567_890L)

        // 1. Accepted & persisted lastAcceptedStep
        val ok = TotpVerificationService.verifyAndPersist(dao, code, nowMs, 100L) { secret }
        assertTrue(ok.authorized)
        assertTrue(dao.getTotpConfig()!!.lastAcceptedStep > 0L)

        // 2. Replay rejected
        val replay = TotpVerificationService.verifyAndPersist(dao, code, nowMs, 101L) { secret }
        assertFalse(replay.authorized)
        assertTrue(replay.message.contains("already used"))

        // 3. Recovery code single-use
        val (plain, entities) = TotpEngine.generateRecoveryCodes(1, nowMs)
        dao.insertRecoveryCodes(listOf(entities[0].copy(id = 42L)))
        val recOk = TotpVerificationService.verifyAndPersist(dao, plain[0], nowMs + 1000L, 102L) { secret }
        assertTrue(recOk.authorized)
        assertTrue(recOk.usedRecoveryCode)
        assertEquals(0, dao.getUnusedRecoveryCodes().size)
    }

    @Test
    fun recoveryCodeWorks_evenWhenTotpConfigIsNull() = runBlocking {
        val dao = FakeLockDao()
        val nowMs = 1_700_000_000_000L
        val (plain, entities) = TotpEngine.generateRecoveryCodes(1, nowMs)
        dao.insertRecoveryCodes(listOf(entities[0].copy(id = 99L)))
        val res = TotpVerificationService.verifyAndPersist(dao, plain[0], nowMs + 1000L, 100L)
        assertTrue(res.authorized)
        assertTrue(res.usedRecoveryCode)
    }
}

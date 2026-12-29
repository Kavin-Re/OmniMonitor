package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Test

class TotpFuzzGuardTest {
    @Test
    fun totpFuzzEmptyRejected() {
        val seed = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        assertFalse(TotpEngine.verifyWithGuards(seed, "", 1_234_567_890_000L, -1L, 0, 0L) is TotpVerifyResult.Accepted)
    }
}

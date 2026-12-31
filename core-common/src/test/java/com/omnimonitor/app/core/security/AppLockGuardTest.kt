package com.omnimonitor.app.core.security

import android.hardware.biometrics.BiometricManager
import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppLockGuardTest {
    @Test
    fun missingBiometricPermission_isReportedAsNotReadyInsteadOfCrashing() {
        assertFalse(AppLockGuard.isBiometricReady { throw SecurityException("Must have USE_BIOMETRIC permission") })
    }

    @Test
    fun biometricReady_onlyOnSuccess() {
        assertTrue(AppLockGuard.isBiometricReady { BiometricManager.BIOMETRIC_SUCCESS })
        assertFalse(AppLockGuard.isBiometricReady { BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED })
    }

    @Test
    fun invalidatedKey_isDeletedSoNextPromptCanCreateAFreshOne() {
        var deletes = 0
        assertTrue(
            AppLockGuard.deleteKeyIfInvalidated(
                probe = { throw KeyPermanentlyInvalidatedException() },
                delete = { deletes++ }
            )
        )
        assertEquals(1, deletes)
    }

    @Test
    fun validKey_isKept() {
        var deletes = 0
        assertFalse(AppLockGuard.deleteKeyIfInvalidated(probe = {}, delete = { deletes++ }))
        assertEquals(0, deletes)
    }
}

package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OwnerSessionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var dao: LockDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        dao = db.lockDao()
        OwnerSession.clear()
        OwnerSetupSecrets.cancelTotpSetup()
        OwnerSetupSecrets.markRecoveryCodesSaved()
    }

    @After
    fun tearDown() {
        OwnerSession.clear()
        db.close()
    }

    private fun totpRow(enabled: Boolean = true) = TotpConfigEntity(
        id = 1, enabled = enabled, partnerMode = false, algorithm = "SHA1", digits = 6, periodSeconds = 30,
        keystoreAlias = "a", encryptedSecretBase64 = "x", ivBase64 = "y", lastAcceptedStep = -1L,
        failedAttempts = 0, lockoutUntilUtc = 0L, updatedAtUtc = 0L
    )

    private fun pairOffer(nowUtc: Long): String =
        FamilyTrustAndPairing.createExpiringPairingOffer("attacker", "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", nowUtc).qrPayload

    @Test
    fun sessionEndsAfterTwoMinutes() {
        OwnerSession.open(nowElapsedMs = 1_000L)
        assertTrue(OwnerSession.isActive(1_000L + OwnerSession.TTL_MS - 1))
        assertFalse(OwnerSession.isActive(1_000L + OwnerSession.TTL_MS))
    }

    @Test
    fun leavingTheAppEndsTheSession_butRotationAndAPickerDoNot() {
        OwnerSession.open(1_000L)
        OwnerSession.onHostStopped(isChangingConfigurations = true)
        assertTrue(OwnerSession.isActive(1_001L))

        OwnerSession.keepThroughPicker()
        OwnerSession.onHostStopped(isChangingConfigurations = false)
        assertTrue(OwnerSession.isActive(1_001L))

        OwnerSession.onPickerResult()
        OwnerSession.onHostStopped(isChangingConfigurations = false)
        assertFalse(OwnerSession.isActive(1_001L))
    }

    @Test
    fun unlock_opensASessionOnlyForTheRightPin_andIsLogged() = runBlocking {
        assertTrue(OwnerAuth.isAuthorized(context, dao))
        ParentCommandEngine.setLocalParentPin(context, "482913")
        assertFalse(OwnerAuth.isAuthorized(context, dao))

        assertFalse(OwnerAuth.unlock(context, dao, "000000").authorized)
        assertFalse(OwnerAuth.isAuthorized(context, dao))

        assertTrue(OwnerAuth.unlock(context, dao, "482913").authorized)
        assertTrue(OwnerAuth.isAuthorized(context, dao))
        assertTrue(dao.observeLockEvents().first().any { it.eventType == "OWNER_SESSION_OPENED" })
    }

    @Test
    fun disabledTotpAlone_isNotACredential() = runBlocking {
        dao.upsertTotpConfig(totpRow(enabled = false))
        assertTrue(OwnerAuth.needsNoUnlock(context, dao))
        dao.upsertTotpConfig(totpRow(enabled = true))
        assertFalse(OwnerAuth.needsNoUnlock(context, dao))
    }

    @Test
    fun pairedChildPhoneWithoutItsOwnCredential_staysLocked() = runBlocking {
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        assertTrue(OwnerAuth.needsNoUnlock(context, dao))
        ParentCommandEngine.setPairedSecretBase32(context, "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP")
        assertFalse(OwnerAuth.needsNoUnlock(context, dao))
    }

    @Test
    fun pairingLink_onAPinOnlyPhone_isRejectedAndStoresNothing() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "482913")
        val now = 1_700_000_000_000L
        val outcome = QrPairingAndCommandHandler.handleScannedPayload(context, dao, pairOffer(now), now, ownerAuthorized = false)
        assertTrue(outcome is QrFamilyOutcome.Rejected)
        assertNull(dao.getTotpConfig())
        assertNull(ParentCommandEngine.getPairedSecretBase32(context))
    }

    @Test
    fun otpauthLink_withoutTheOwner_isRejectedAndStoresNothing() = runBlocking {
        val uri = "otpauth://totp/x?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=x"
        val outcome = QrPairingAndCommandHandler.handleScannedPayload(context, dao, uri, 1L, ownerAuthorized = false)
        assertTrue(outcome is QrFamilyOutcome.Rejected)
        assertNull(dao.getTotpConfig())
        assertNull(ParentCommandEngine.getPairedSecretBase32(context))
    }

    @Test
    fun pairing_worksForTheOwner() = runBlocking {
        dao.upsertTotpConfig(totpRow())
        val now = 1_700_000_000_000L
        val outcome = QrPairingAndCommandHandler.handleScannedPayload(context, dao, pairOffer(now), now, ownerAuthorized = true)
        assertTrue(outcome is QrFamilyOutcome.Paired)
        assertNotNull(ParentCommandEngine.getPairedSecretBase32(context))
    }

    @Test
    fun newTotpSecret_replacesTheOldOneOnlyAfterACodeFromItIsConfirmed() = runBlocking {
        dao.upsertTotpConfig(totpRow())
        val now = 1_700_000_000_000L
        val secret = TotpEngine.decodeBase32(OwnerSetupSecrets.beginTotpSetup())
        val good = TotpEngine.generateCodeAtTime(secret, now / 1000L)
        val bad = if (good == "000000") "000001" else "000000"
        val wrap: (ByteArray) -> Pair<String, String> = { "new" to "iv" }

        assertFalse(OwnerSetupSecrets.confirmTotpSetup(dao, bad, now, wrap))
        assertEquals("x", dao.getTotpConfig()!!.encryptedSecretBase64)
        assertNotNull(OwnerSetupSecrets.pendingTotpSecret.value)

        assertTrue(OwnerSetupSecrets.confirmTotpSetup(dao, good, now, wrap))
        assertEquals("new", dao.getTotpConfig()!!.encryptedSecretBase64)
        assertNull(OwnerSetupSecrets.pendingTotpSecret.value)
        assertEquals(6, OwnerSetupSecrets.recoveryCodes.value.size)
        assertEquals(6, dao.getUnusedRecoveryCodes().size)
    }
}

package com.omnimonitor.app.feature.lockout

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UnlockAndCallTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private lateinit var db: AppDatabase
    private lateinit var dao: LockDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        dao = db.lockDao()
        ParentCommandEngine.setLocalParentPin(context, "4829")
    }

    @After
    fun tearDown() = db.close()

    private suspend fun enter(code: String, at: Long = now) =
        TotpVerificationService.verifyWithPinOrTotp(context, dao, code, at, at - now + 1_000L)

    @Test
    fun recoveryCode_worksWhileThePinIsLocked_andClearsTheLock() = runBlocking {
        OwnerSetupSecrets.createRecoveryCodes(dao)
        val code = OwnerSetupSecrets.recoveryCodes.value.first()
        repeat(5) { enter("1111") }
        assertFalse(enter("4829").authorized)
        assertTrue(enter(code).authorized)
        assertTrue(enter("4829").authorized)
    }

    @Test
    fun wrongRecoveryCodes_doNotLockThePin() = runBlocking {
        repeat(6) { assertFalse(enter("AAAA-BBBB-CCCC-DDDD").authorized) }
        assertTrue(enter("4829").authorized)
    }

    @Test
    fun wrongPins_stillLock_whenThereIsNoAuthenticator() = runBlocking {
        repeat(5) { assertFalse(enter("482911").authorized) }
        assertTrue(enter("4829").message.startsWith("Entry is paused"))
    }

    @Test
    fun tenAuthenticatorCodesInARow_neverCountAsWrongPins() = runBlocking {
        val secret = ByteArray(20) { it.toByte() }
        dao.upsertTotpConfig(
            TotpConfigEntity(1, true, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L)
        )
        repeat(10) { n ->
            val at = now + n * 30_000L
            val code = TotpEngine.generateCodeAtTime(secret, at / 1000L)
            val outcome = TotpVerificationService.verifyWithPinOrTotp(context, dao, code, at, 1_000L + n) { secret }
            assertTrue("unlock $n: ${outcome.message}", outcome.authorized)
            // Typing the same code again is not a guess either.
            assertFalse(TotpVerificationService.verifyWithPinOrTotp(context, dao, code, at, 1_000L + n) { secret }.authorized)
        }
        assertTrue(enter("4829", now + 400_000L).authorized)
    }

    @Test
    fun existingRecoveryCodes_surviveLaterSetupSteps() = runBlocking {
        OwnerSetupSecrets.createRecoveryCodes(dao)
        val written = OwnerSetupSecrets.recoveryCodes.value.first()
        OwnerSetupSecrets.markRecoveryCodesSaved()
        OwnerSetupSecrets.ensureRecoveryCodes(dao)
        assertTrue(OwnerSetupSecrets.recoveryCodes.value.isEmpty())
        assertTrue(enter(written).authorized)
    }

    @Test
    fun voiceChatInsideAGame_doesNotStopTheLock_butACallOnScreenDoes() {
        val idle = TelephonyManager.CALL_STATE_IDLE
        val voip = AudioManager.MODE_IN_COMMUNICATION
        assertFalse(ProtectedPackageGuard.shouldYieldForCall(idle, voip, "com.example.racer"))
        assertFalse(ProtectedPackageGuard.shouldYieldForCall(idle, voip, null))
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(idle, voip, "com.whatsapp"))
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(idle, voip, "com.maker.dialer", defaultDialer = "com.maker.dialer"))
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(TelephonyManager.CALL_STATE_RINGING, 0, "com.example.racer"))
        assertFalse(ProtectedPackageGuard.shouldYieldForCall(idle, AudioManager.MODE_IN_CALL, "com.example.racer"))
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(idle, AudioManager.MODE_IN_CALL, "com.google.android.dialer"))
    }

    @Test
    fun deviceOwnerCommand_namesARealReceiver() {
        val command = DeviceOwnerEnforcer.provisioningCommand(context)
        val component = ComponentName.unflattenFromString(command.substringAfterLast(' '))!!
        assertEquals(context.packageName, component.packageName)
        assertNotNull(context.packageManager.getReceiverInfo(component, 0))
    }
}

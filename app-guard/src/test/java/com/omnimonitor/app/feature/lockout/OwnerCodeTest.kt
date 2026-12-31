package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A child who plays with the code field must not be able to lock the owner out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OwnerCodeTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val now = 1_800_000_000_000L

    private suspend fun check(code: String) = TotpVerificationService.verifyWithPinOrTotp(context, dao, code, now, 1_000_000L)

    @Test
    fun emptyTapsAreNotWrongPins() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        repeat(12) { assertFalse(check("  ").authorized) }
        assertTrue(check("4829").authorized)
    }

    @Test
    fun aRecoveryCodeWorksWhilePinAndAuthenticatorArePaused() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        dao.upsertTotpConfig(TotpConfigEntity(1, true, false, "SHA1", 6, 30, "alias", "x", "y", 0L, 9, now + 30 * 60_000L, now))
        OwnerSetupSecrets.createRecoveryCodes(dao)
        val good = OwnerSetupSecrets.recoveryCodes.value.first()
        repeat(5) { check("1111") }
        assertTrue(check("4829").message.contains("paused"))
        assertFalse(check("AAAA-BBBB-CCCC-DDDD").authorized)
        assertTrue(check(good).authorized)
        assertFalse("used once", check(good).authorized)
    }

    @Test
    fun aPauseIsNamedInMinutes() {
        assertEquals("Entry is paused for 5 minutes. A recovery code still works.", TotpVerificationService.paused(272_000L))
        assertEquals("Entry is paused for 1 minute. A recovery code still works.", TotpVerificationService.paused(1_000L))
    }

    @Test
    @Config(sdk = [31]) // From Android 13 on Robolectric always has a network clock.
    fun anOfflineRestartWithTheClockMovedDoesNotShortenThePause() {
        fun boot(count: Int) = Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, count)
        fun pin(utc: Long, elapsed: Long) = ParentCommandEngine.verifyLocalParentPinWithGuard(context, "4829", utc, elapsed).authorized
        boot(1)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        repeat(5) { ParentCommandEngine.verifyLocalParentPinWithGuard(context, "1111", now, 1_000_000L) }
        boot(2)
        assertFalse(pin(now + 6 * 60_000L, 30_000L))
        assertTrue(pin(now + 11 * 60_000L, 5 * 60_000L))
    }

    @Test
    fun longAfterThePause_aRestartDoesNotBringItBack() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        repeat(5) { ParentCommandEngine.verifyLocalParentPinWithGuard(context, "1111", now, 1_000_000L) }
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 2)
        assertTrue(ParentCommandEngine.verifyLocalParentPinWithGuard(context, "4829", now + 3_600_000L, 30_000L).authorized)
    }

    @Test
    fun aClockSetBackDoesNotSilenceAlerts() {
        assertTrue(OmniNotificationRouter.shouldNotify("clock_test", 60_000L, now))
        assertFalse(OmniNotificationRouter.shouldNotify("clock_test", 60_000L, now + 1_000L))
        assertTrue(OmniNotificationRouter.shouldNotify("clock_test", 60_000L, now - 3_600_000L))
    }
}

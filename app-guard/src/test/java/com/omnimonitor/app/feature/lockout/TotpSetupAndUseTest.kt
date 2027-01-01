package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.Security
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The authenticator from its setup to every way of using it, with a Keystore that works and one that does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class TotpSetupAndUseTest {
    @get:Rule(order = 0) val state = GuardStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private var now = 1_800_000_000_000L
    private val scanned = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"

    @Before
    fun setUp() {
        Security.addProvider(FakeKeystoreProvider())
    }

    @After
    fun tearDown() {
        Security.removeProvider("AndroidKeyStore")
        FakeKeystoreProvider.keys.clear()
    }

    private fun code(secret: String, atMs: Long = now) =
        TotpEngine.generateCodeAtTime(TotpEngine.decodeBase32(secret), atMs / 1000L)

    private fun wrong(secret: String): String =
        (0..9).map { "$it".repeat(6) }.first { guess -> (-400..400).none { code(secret, now + it * 30_000L) == guess } }

    private suspend fun setUpTotp(): String {
        val secret = OwnerSetupSecrets.beginTotpSetup()
        assertEquals(TotpSetupResult.DONE, OwnerSetupSecrets.confirmTotpSetup(dao, code(secret), now))
        now += 60_000L
        return secret
    }

    private suspend fun check(typed: String) = TotpVerificationService.verifyWithPinOrTotp(context, dao, typed, now, 1_000_000L)
    private suspend fun scan(text: String, owner: Boolean = true) =
        QrPairingAndCommandHandler.handleScannedPayload(context, dao, text, now, ownerAuthorized = owner)
    private suspend fun rows(type: String) = dao.getLockEventsBetween(0L, Long.MAX_VALUE).filter { it.eventType == type }

    @Test
    fun aNewAuthenticator_unlocks_onceForEachCode_withOrWithoutSpaces() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "482913")
        val secret = setUpTotp()
        assertFalse("never in plain text", secret in dao.getTotpConfig().toString())
        val shown = code(secret).let { "${it.take(3)} ${it.drop(3)}" }
        val first = check(shown)
        assertTrue(first.authorized)
        assertEquals(UnlockMethod.TOTP, first.method)
        assertFalse("used", check(shown).authorized)
        val recovery = OwnerSetupSecrets.recoveryCodes.value.first()
        assertTrue(check(recovery.replace('-', ' ')).authorized)
        assertFalse("used", check(recovery).authorized)
    }

    @Test
    fun setup_usesTheSameTimeAsAnUnlock_whenTheTrustedTimeIsBehind() = runBlocking {
        TrustedTimeClock::class.java.getDeclaredField("behindWallClock").apply { isAccessible = true }.set(TrustedTimeClock, true)
        val wall = System.currentTimeMillis()
        val secret = OwnerSetupSecrets.beginTotpSetup()
        assertEquals(TotpSetupResult.DONE, OwnerSetupSecrets.confirmTotpSetup(dao, code(secret, wall), wall - 3 * 60 * 60_000L))
    }

    @Test
    fun aBrokenKeystore_changesNothing_andCrashesNothing() = runBlocking {
        val secret = setUpTotp()
        val before = dao.getTotpConfig()
        Security.removeProvider("AndroidKeyStore")
        val next = OwnerSetupSecrets.beginTotpSetup()
        assertEquals(TotpSetupResult.NO_SAFE_STORAGE, OwnerSetupSecrets.confirmTotpSetup(dao, code(next), now))
        assertEquals(before, dao.getTotpConfig())
        dao.upsertTotpConfig(before!!.copy(enabled = false))
        assertTrue(scan("otpauth://totp/x?secret=$scanned") is QrFamilyOutcome.Rejected)
        assertEquals(false, dao.getTotpConfig()!!.enabled)
        Security.addProvider(FakeKeystoreProvider())
        dao.upsertTotpConfig(before)
        assertTrue("the old one still works", check(code(secret)).authorized)
    }

    @Test
    fun settingUpAgain_keepsTheScreenshotChoice_andTheSwitchKeepsUsedCodesUsed() = runBlocking {
        val secret = setUpTotp()
        assertTrue(check(code(secret)).authorized)
        val used = dao.getTotpConfig()!!.lastAcceptedStep
        OwnerSetupSecrets.setPartnerMode(dao, true)
        assertEquals(used, dao.getTotpConfig()!!.lastAcceptedStep)
        setUpTotp()
        assertTrue(dao.getTotpConfig()!!.partnerMode)
    }

    @Test
    fun anImportedCode_mustBeOfAKindThatWorksHere_andReplacesNothing() = runBlocking {
        for (bad in listOf("$scanned&algorithm=SHA256", "$scanned&digits=8", "$scanned&period=60", "MFRGG")) {
            assertTrue(bad, scan("otpauth://totp/x?secret=$bad") is QrFamilyOutcome.Rejected)
            assertNull(bad, dao.getTotpConfig())
            assertNull(bad, ParentCommandEngine.getPairedSecretBase32(context))
        }
        assertTrue(scan("otpauth://totp/x?secret=$scanned&algorithm=SHA1&digits=6&period=30") is QrFamilyOutcome.Paired)
        assertTrue(check(code(scanned)).authorized)
        val before = dao.getTotpConfig()
        assertTrue(scan("otpauth://totp/x?secret=MFRGGZDFMZTWQ2LKMFRGGZDFMZTWQ2LK") is QrFamilyOutcome.Rejected)
        assertEquals(before, dao.getTotpConfig())
    }

    @Test
    fun afterARestore_pairingTurnsTheAuthenticatorOnAgain_andSaysSo() = runBlocking {
        dao.upsertTotpConfig(TotpConfigEntity(1, false, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L))
        fun offer() = FamilyTrustAndPairing.createExpiringPairingOffer("parent", scanned, now).qrPayload
        val paired = scan(offer()) as QrFamilyOutcome.Paired
        assertTrue(paired.message, "unlock this one" in paired.message)
        assertTrue(check(code(scanned)).authorized)
        now += 60_000L
        val again = scan(offer()) as QrFamilyOutcome.Paired
        assertTrue(again.message, "stays in use" in again.message)
    }

    @Test
    fun whileTheAuthenticatorIsPaused_thePinWorks_andTheMessageSaysWhatIsPaused() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val secret = setUpTotp()
        dao.upsertTotpConfig(dao.getTotpConfig()!!.copy(failedAttempts = 9, lockoutUntilUtc = now + 5 * 60_000L))
        val refused = check(code(secret))
        assertFalse(refused.authorized)
        assertEquals("That PIN did not match, and codes from the authenticator are paused for 5 minutes.", refused.message)
        assertTrue(check("4829").authorized)
    }

    @Test
    fun guessingStopsAfterAFewCodes() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val secret = setUpTotp()
        val guess = wrong(secret)
        repeat(12) { assertFalse(check(guess).authorized) }
        assertFalse("the right code does not help during the pause", check(code(secret)).authorized)
        assertTrue(check(OwnerSetupSecrets.recoveryCodes.value.first()).authorized)
    }

    @Test
    fun aWrongAuthenticatorCodeDuringThePinPause_isStillWrittenDown() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val secret = setUpTotp()
        repeat(5) { check("1111") }
        assertTrue("paused" in check("4829").message)
        assertTrue(check(wrong(secret)).wrongGuess)
        assertFalse("nothing is checked", check("1111").wrongGuess)
    }

    @Test
    fun manyUnlocksWithTheAuthenticator_areNamedTotp_andNeverSuspicious() = runBlocking {
        SystemClock.setCurrentTimeMillis(now)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val secret = setUpTotp()
        repeat(6) {
            val outcome = check(code(secret))
            assertEquals(UnlockMethod.TOTP, outcome.unlock!!.method)
            now += 5 * 60_000L
        }
        assertEquals(emptyList<Any>(), rows(ParentAuditTracker.SUSPICIOUS))
        val unlocks = dao.getLockEventsBetween(0L, Long.MAX_VALUE).filter { "TOTP" in it.detail.orEmpty() || "PIN" in it.detail.orEmpty() }
        assertTrue(unlocks.isNotEmpty())
        assertTrue("$unlocks", unlocks.none { "PIN" in it.detail.orEmpty() })
    }

    @Test
    fun everyDoorUsesTheSameCheck() {
        val allowed = setOf("TotpVerificationService.kt", "ParentCommandEngine.kt")
        val own = Regex("verifyAndPersist\\(|verifyLocalParentPin(WithGuard)?\\(|verifyWithGuards\\(")
        val others = File("src/main/java").walk().filter { it.extension == "kt" && it.name !in allowed && own.containsMatchIn(it.readText()) }
            .map { it.name }.toSet()
        // The engine defines it, and the setup checks a secret that is not active yet.
        assertEquals(setOf("TotpEngine.kt", "OwnerSession.kt"), others)
    }

    @Test
    fun anOldBackup_bringsBackNeitherUsedCodesNorAReplacedAuthenticator() = runBlocking {
        val pass = "correct horse".toCharArray()
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val old = setUpTotp()
        val codes = OwnerSetupSecrets.recoveryCodes.value
        OwnerSetupSecrets.markRecoveryCodesSaved()
        val backup = ByteArrayOutputStream().also { GuardBackup.export(context, it, pass) }.toByteArray()
        assertTrue(check(codes[0]).authorized)
        val new = setUpTotp()

        assertFalse(GuardBackup.restore(context, backup.inputStream(), pass).authenticatorMustBeSetUpAgain)
        assertFalse("used after the backup", check(codes[0]).authorized)
        assertTrue(check(codes[1]).authorized)
        assertFalse("replaced", check(code(old)).authorized)
        assertTrue(check(code(new)).authorized)
    }

    @Test
    fun aBackupOnANewPhone_bringsTheRecoveryCodes_butAsksForANewAuthenticator() = runBlocking {
        val pass = "correct horse".toCharArray()
        setUpTotp()
        val codes = OwnerSetupSecrets.recoveryCodes.value
        OwnerSetupSecrets.markRecoveryCodesSaved()
        val backup = ByteArrayOutputStream().also { GuardBackup.export(context, it, pass) }.toByteArray()

        FakeKeystoreProvider.keys.clear()
        dao.replaceRecoveryCodes(emptyList())
        dao.upsertTotpConfig(dao.getTotpConfig()!!.copy(enabled = false))
        assertTrue(GuardBackup.restore(context, backup.inputStream(), pass).authenticatorMustBeSetUpAgain)
        assertFalse(dao.getTotpConfig()!!.enabled)
        ParentCommandEngine.setLocalParentPin(context, "7315")
        assertTrue(check(codes[0]).authorized)
    }

    @Test
    fun theSetup_showsAQrCodeForTheOtherPhone() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking { OwnerSetupSecrets.beginTotpSetup() }
        OwnerSession.open()
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 3) }
        val picture = hasContentDescription("For the authenticator app on your own phone")
        compose.waitForIdle()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(picture)
        assertNotNull(compose.onNode(picture).fetchSemanticsNode())
    }
}

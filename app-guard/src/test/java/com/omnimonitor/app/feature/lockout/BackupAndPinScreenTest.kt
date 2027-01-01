package com.omnimonitor.app.feature.lockout

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.io.File
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Runs in both flavors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupAndPinScreenTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val file = File(context.cacheDir, "chosen.ombk")
    private var finished = 0
    private var restarted = 0

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    /** Runs the main thread too, also when [condition] does not look at the screen. */
    private fun until(condition: () -> Boolean) = compose.waitOnMain(30_000) {
        compose.waitForIdle()
        condition()
    }

    private fun waitFor(text: String) = until { shows(text) }

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    private fun type(tag: String, text: String) = compose.onNodeWithTag(tag).performScrollTo().performTextInput(text)

    /** With the number keys of the app. They come up with the first tap into the field. */
    private fun typeNewPin(pin: String, repeat: String) {
        compose.onNodeWithTag(NEW_PIN_TAG).performScrollTo().performClick()
        compose.typeDigits(NEW_PIN_TAG, pin)
        tap("Next")
        compose.typeDigits(NEW_PIN_TAG, repeat)
    }

    /** What the file picker was asked for, answered with [file]. */
    private fun answerPicker(): Intent {
        until { shadowOf(compose.activity).peekNextStartedActivityForResult() != null }
        val asked = shadowOf(compose.activity).nextStartedActivityForResult.intent
        compose.runOnUiThread {
            shadowOf(compose.activity).receiveResult(asked, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
        }
        return asked
    }

    // ---- Backup in the console

    private fun backupIsInTheGuardTabFor(role: DeviceRole) {
        ParentCommandEngine.setRole(context, role)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 3) }
        compose.waitForIdle()
        for (button in listOf("Save Backup", "Restore Backup")) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(button))
            compose.onAllNodesWithText(button).assertCountEquals(1)
        }
    }

    @Test
    fun aStandalonePhone_canSaveABackup() = backupIsInTheGuardTabFor(DeviceRole.STANDALONE)

    @Test
    fun aParentsPhone_canSaveABackup() =
        backupIsInTheGuardTabFor(DeviceRole.entries.first { it != DeviceRole.STANDALONE && it != DeviceRole.CHILD_MANAGED })

    @Test
    fun aChildsPhone_canSaveABackup() = backupIsInTheGuardTabFor(DeviceRole.CHILD_MANAGED)

    @Test
    fun savingAsksForThePin_andForTheSamePassphraseTwice() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking { GameLockoutCoordinator.ensureDefaultGamesPool(context) }
        var message = ""
        compose.setContent {
            val gate = rememberOwnerGate(dao)
            OwnerGateDialog(gate)
            BackupCard(gate, rememberBackupActions(onRestored = { restarted++ }) { message = it })
        }
        compose.onAllNodesWithTag(BACKUP_PASSPHRASE_TAG).assertCountEquals(0)
        compose.onNodeWithText("Save Backup").performClick()
        compose.onNodeWithTag(BACKUP_PASSPHRASE_TAG).performTextInput("correct horse")
        compose.onNodeWithTag(BACKUP_REPEAT_TAG).performTextInput("correct hors")
        compose.onNodeWithText("Choose Where to Save").performClick()
        until { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        assertNull(shadowOf(compose.activity).peekNextStartedActivityForResult())
        compose.typeCode(OWNER_GATE_INPUT_TAG, "4829")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        until { "same password" in message }

        compose.onNodeWithTag(BACKUP_REPEAT_TAG).performTextInput("e")
        assertTrue(needsBackupBeforeRelease(GuardBackup.lastExportUtc(context), isTestBuild = true))
        compose.onNodeWithText("Choose Where to Save").performClick()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, answerPicker().action)
        until { "saved and checked" in message }
        file.inputStream().use { GuardBackup.verify(context, it, "correct horse".toCharArray()) }
        assertFalse(needsBackupBeforeRelease(GuardBackup.lastExportUtc(context), isTestBuild = true))
        assertFalse("releases update in place", needsBackupBeforeRelease(0L, isTestBuild = false))
    }

    // ---- First run

    private fun showSetup() = compose.setContent {
        val seconds = rememberOwnerSessionSeconds()
        FirstRunSetupScreen(
            ownerUnlocked = seconds.value > 0L, onFinished = { finished++ }, onOpenConsole = {}, onRestored = { restarted++ }
        )
    }

    @Test
    fun aMistypedPin_isNotSaved_andTheCodesMustBeKept() {
        showSetup()
        typeNewPin("4829", "4820")
        tap("Save and Continue")
        waitFor("The two PINs are not the same.")
        assertFalse(ParentCommandEngine.hasLocalParentPin(context))

        compose.onNodeWithContentDescription("Delete last digit").performScrollTo().performClick()
        compose.typeDigits(NEW_PIN_TAG, "9")
        tap("Save and Continue")
        waitFor("Save your recovery codes")
        assertTrue(ParentCommandEngine.verifyLocalParentPin(context, "4829"))
        assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)

        val done = "Saved, Continue"
        compose.onNodeWithText(done).assertIsNotEnabled()
        type(RECOVERY_CODE_CHECK_TAG, "nothing")
        compose.onNodeWithText(done).assertIsNotEnabled()
        compose.onNodeWithTag(RECOVERY_CODE_CHECK_TAG).performTextReplacement(OwnerSetupSecrets.recoveryCodes.value.last().lowercase())
        compose.waitForIdle()
        compose.onNodeWithText(done).assertIsEnabled()
        tap(done)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            waitFor("Turn on time reminders")
            tap("Not Now")
        }
        until { finished == 1 }
    }

    @Test
    fun codesCanBeSavedToAFile() {
        runBlocking { OwnerSetupSecrets.createRecoveryCodes(dao) }
        OwnerSession.open()
        showSetup()
        tap("Save as File")
        assertEquals("text/plain", answerPicker().type)
        until { OwnerSetupSecrets.recoveryCodesKept.value }
        val codes = OwnerSetupSecrets.recoveryCodes.value
        assertTrue(codes.isNotEmpty() && codes.all { it in file.readText() })
    }

    @Test
    fun aBackupCanBeRestoredOnTheFirstScreen_andAsksForANewPin() {
        runBlocking {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(rule.copy(dailyBudgetMs = 45 * 60_000L))
            file.outputStream().use { GuardBackup.export(context, it, "correct horse".toCharArray()) }
            dao.upsertRule(rule.copy(dailyBudgetMs = 10 * 60_000L))
        }
        showSetup()
        tap("I Have a Backup")
        type(BACKUP_PASSPHRASE_TAG, "correct horse")
        tap("Choose the Backup File")
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, answerPicker().action)
        until { restarted == 1 }
        assertEquals(45L, runBlocking { dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!.dailyBudgetMs } / 60_000L)
        assertTrue(GuardBackup.isWaitingForPin(context))
    }

    @Test
    fun afterARestore_thereIsNoWayAroundTheNewPin() {
        val backup = runBlocking {
            GameLockoutCoordinator.ensureDefaultGamesPool(context)
            java.io.ByteArrayOutputStream().also { GuardBackup.export(context, it, "correct horse".toCharArray()) }.toByteArray()
        }
        runBlocking { GuardBackup.restore(context, backup.inputStream(), "correct horse".toCharArray()) }
        showSetup()
        waitFor("Choose a new PIN")
        assertFalse(shows("Skip for Now"))
        typeNewPin("7315", "7315")
        tap("Save PIN and Continue")
        until { ParentCommandEngine.hasLocalParentPin(context) }
        assertTrue(ParentCommandEngine.verifyLocalParentPin(context, "7315"))
        assertNotNull(GuardBackup.notice(context))
    }

    @Test
    fun aPhoneWithALock_isNotReplacedFromTheFirstScreen() {
        runBlocking {
            dao.upsertTotpConfig(
                com.omnimonitor.app.core.database.entity.TotpConfigEntity(1, true, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L)
            )
        }
        showSetup()
        tap("I Have a Backup")
        type(BACKUP_PASSPHRASE_TAG, "correct horse")
        tap("Choose the Backup File")
        waitFor("This phone already has a lock.")
        assertNull(shadowOf(compose.activity).peekNextStartedActivityForResult())
    }

    @Test
    fun theShuffledKeypad_typesIntoTheFieldThatWasTouchedLast() {
        val pin = NewPinState()
        "4829".forEach { pin.type(it.digitToInt()) }
        assertEquals("Enter the same PIN again in the second field.", pin.problem)
        pin.repeatFocused = true
        "4820".forEach { pin.type(it.digitToInt()) }
        assertNotNull(pin.problem)
        pin.backspace()
        pin.type(9)
        assertNull(pin.problem)
    }
}

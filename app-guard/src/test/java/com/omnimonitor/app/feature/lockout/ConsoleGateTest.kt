package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConsoleGateTest {
    @get:Rule(order = 0)
    val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var runs = 0

    @Before
    fun setUp() {
        ParentCommandEngine.setLocalParentPin(context, "482913")
    }

    private fun showGate(): OwnerGateState {
        lateinit var gate: OwnerGateState
        compose.setContent {
            gate = rememberOwnerGate(AppDatabase.getInstance(context).lockDao())
            OwnerGateDialog(gate)
        }
        compose.waitForIdle()
        return gate
    }

    private fun openDialog(gate: OwnerGateState) {
        compose.runOnUiThread { gate.require("Pause the game limit") { runs++ } }
        compose.waitOnMain(5_000) { gate.pending != null }
    }

    @Test
    fun protectedAction_runsOnlyAfterTheRightPin() {
        val gate = showGate()
        openDialog(gate)
        assertEquals(0, runs)
        compose.typeCode(OWNER_GATE_INPUT_TAG, "111111")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitForIdle()
        assertEquals(0, runs)

        compose.waitOnMain(5_000) {
            compose.onNodeWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.isEmpty()
        }
        compose.typeCode(OWNER_GATE_INPUT_TAG, "482913")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitOnMain(5_000) { runs == 1 }

        // The session is open now, so the next change needs no PIN.
        compose.runOnUiThread { gate.require("Another change") { runs++ } }
        compose.waitOnMain(5_000) { runs == 2 }
        compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).assertCountEquals(0)
    }

    @Test
    fun cancel_dropsTheAction() {
        val gate = showGate()
        openDialog(gate)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(0, runs)
    }

    @Test
    fun realConsole_changesNothingUntilThePinIsAccepted() {
        val dao = AppDatabase.getInstance(context).lockDao()
        runBlocking {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 45 * 60_000L))
        }
        fun budgetMin() = runBlocking {
            dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!.dailyBudgetMs / 60_000L
        }
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 2) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("30m"))
        compose.onNodeWithText("30m").performClick()
        compose.waitOnMain(5_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(45L, budgetMin())

        compose.typeCode(OWNER_GATE_INPUT_TAG, "482913")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.waitOnMain(5_000) { budgetMin() == 30L }
    }

    /** While OmniGuard protects itself, a setup page opens with the owner's window, or Android's page closes again. */
    @Test
    fun aSetupPage_asksForThePinOnAProtectedPhone_andOnlyThere() {
        val app = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.AppOpsManager::class.java)).setMode(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, android.app.AppOpsManager.MODE_IGNORED
        )
        val step = SetupStep.USAGE.button
        compose.setContent { LockoutRoute(usageAccessGranted = false, initialTabIndex = 0) }
        fun tapStep() {
            compose.waitOnMain(10_000) { runCatching { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(step)) }.isSuccess }
            // The bottom bar may lie over the button.
            val button = compose.onNode(hasText(step)).fetchSemanticsNode()
            compose.runOnUiThread { button.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!() }
        }
        tapStep()
        compose.waitOnMain(5_000) { app.peekNextStartedActivity() != null }
        assertEquals(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS, app.nextStartedActivity.action)
        assertTrue(!OwnerWindow.isOpen())

        SelfProtection.setEnabled(context, true)
        tapStep()
        compose.waitOnMain(5_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(null, app.peekNextStartedActivity())
        compose.typeCode(OWNER_GATE_INPUT_TAG, "482913")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.waitOnMain(5_000) { app.peekNextStartedActivity() != null }
        assertEquals(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS, app.nextStartedActivity.action)
        assertTrue(OwnerWindow.isOpen())
    }

    @Test
    fun mergedManifest_asksForBiometricPermission() {
        val requested = context.packageManager
            .getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions
        assertTrue(requested!!.contains(android.Manifest.permission.USE_BIOMETRIC))
    }

    /**
     * Every button and switch in the console either goes through the gate or is on this list of harmless ones.
     * Adding a control without either fails here.
     */
    @Test
    fun everyConsoleControl_isGatedOrKnownToBeHarmless() {
        val harmless = listOf(
            "context.startActivity(", "openSettings(", "openOemAutostartOrBatterySettings(context)", "GameLockoutCoordinator.startEnforcementService(context)",
            "ParentModeManager.endNow(", "showA11yPrePrompt", "OwnerSession.clear()", "markRecoveryCodesSaved", "cancelTotpSetup",
            "confirmTotpSetup", "editsPin = !", "showOtherApps = !", "open(true.takeIf", "open(false.takeIf",
            "editedLimit = SeparateLimitEdit(", "setPrimaryClip", "shareTokenLink", "showTechDiagnostics = !",
            "showAdbSheet = !", "showComputerSetup = !", "adminRequest.launch(", "copy(\"", "confirmRemoval = false }", "confirmChildSwitch = false }", "showMoreControls = !", "usageOpen = ", "selectedTab = 3", "fixWebFilter()", "allowNotifications()", "pinWidget()", "applySignedParentCommand"
        )
        val folder = File("src/main/java/com/omnimonitor/app/feature/lockout")
        val source = File(folder, "LockoutScreen.kt").readText().substringBefore("fun LockoutScreen(") +
            File(folder, "SelfProtectionCard.kt").readText() + File("../core-common/src/main/java/com/omnimonitor/app/ui/components/ReleaseUpdateCard.kt").readText().replace(" ask(", " gate.require(") +
            File(folder, "BackupCard.kt").readText()
        val ungated = Regex("(onClick|onCheckedChange) = \\{").findAll(source).map { match ->
            var depth = 0
            var end = match.range.last
            do {
                if (source[end] == '{') depth++ else if (source[end] == '}') depth--
                end++
            } while (depth > 0)
            source.substring(match.range.first, end)
        }.filter { body -> "gate.require(" !in body && harmless.none { it in body } }.toList()
        assertEquals("Ungated controls:\n" + ungated.joinToString("\n---\n"), 0, ungated.size)
    }
}

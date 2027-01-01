package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.view.WindowManager
import android.os.SystemClock
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = android.app.Application::class)
class LockedAppActivityTest {
    @get:Rule(order = 0)
    val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val game = "com.example.racer"

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking { GameLockoutCoordinator.ensureDefaultGamesPool(context) }
    }

    private fun lockScreen(reason: String, pkg: String = game) = Intent(context, LockedAppActivity::class.java)
        .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, pkg)
        .putExtra(LockedAppActivity.EXTRA_REASON, reason)
        .putExtra(LockedAppActivity.EXTRA_RULE_ID, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)

    private fun shows(text: String) =
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: () -> Boolean) = compose.waitUntil(30_000) { what() }

    private fun enterPin(pin: String) {
        pick(ParentGrant.PASS_15)
        compose.typeCode(PARENT_MODE_INPUT_TAG, pin)
        compose.onNodeWithText(ParentGrant.PASS_15.button).performScrollTo().performClick()
    }

    private fun pick(grant: ParentGrant) {
        waitFor { shows(grant.chip) }
        compose.onNodeWithText(grant.chip).performScrollTo().performClick()
        waitFor { compose.onAllNodesWithTag(PARENT_MODE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun passes() = runBlocking { dao.getActiveTimers().filter { it.timerType == "PASS" } }

    @Test
    fun namesTheAppAndTheReason_andCannotBeCaptured() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Racing time is used up")).use { scenario ->
            waitFor { shows(game) && shows("Racing time is used up") }
            scenario.onActivity {
                assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
    }

    @Test
    fun aSecondLockedApp_replacesTheFirstOnTheSameScreen() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("First reason")).use { scenario ->
            waitFor { shows("First reason") }
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, lockScreen("Second reason", "com.example.puzzle")) }
            waitFor { shows("Second reason") && shows("com.example.puzzle") }
            assertFalse(shows("First reason"))
        }
    }

    @Test
    fun theRightPin_startsAPassForTheRule_andClosesTheScreen() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            enterPin("4829")
            waitFor { activity.isFinishing }
            val pass = passes().single()
            assertEquals(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, pass.ruleId)
            assertEquals(15 * 60_000L, pass.expiresAtUtc - pass.startedAtUtc)
        }
    }

    @Test
    fun aWrongPin_saysSo_andKeepsTheScreen() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            enterPin("1111")
            waitFor { shows("That PIN did not match") }
            scenario.onActivity { assertFalse(it.isFinishing) }
            assertTrue(passes().isEmpty())
        }
    }

    @Test
    fun goHome_opensTheLauncher_withoutUnlocking() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            waitFor { shows("Go Home") }
            compose.onNode(hasText("Go Home")).performScrollTo().performClick()
            scenario.onActivity {
                assertTrue(it.isFinishing)
                val started = shadowOf(it).nextStartedActivity
                assertEquals(Intent.ACTION_MAIN, started.action)
                assertTrue(started.hasCategory(Intent.CATEGORY_HOME))
            }
            assertTrue(passes().isEmpty())
        }
    }

    // --- The parent's way in, and what must not be left behind ---

    private fun startsParentMode(intent: Intent, openLabel: String? = PARENT_MODE_OPEN_LABEL) {
        ActivityScenario.launch<LockedAppActivity>(intent).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            if (openLabel != null) {
                waitFor { shows(openLabel) }
                compose.onNodeWithText(openLabel).performScrollTo().performClick()
            }
            waitFor { compose.onAllNodesWithTag(PARENT_MODE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(PARENT_MODE_START_LABEL).assertIsNotEnabled()
            compose.typeCode(PARENT_MODE_INPUT_TAG, "4829")
            compose.onNodeWithText(PARENT_MODE_START_LABEL).performScrollTo().performClick()
            waitFor { activity.isFinishing }
            assertTrue(ParentModeManager.isActive(context))
            assertNull("the app that was wanted stays open", shadowOf(activity).nextStartedActivity)
        }
        assertTrue("no pass is spent", passes().isEmpty())
    }

    @Test
    fun parentMode_startsFromTheLaunchDialog() = startsParentMode(
        lockScreen("Time left today").putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, true)
            .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40)
    )

    @Test
    fun parentMode_startsFromTheSharedChooser() = startsParentMode(
        lockScreen("x", "com.google.android.youtube").putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
            .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40),
        openLabel = PARENT_PANEL_OPEN_LABEL
    )

    @Test
    fun parentMode_startsFromTheQuickSettingsTile() =
        startsParentMode(LockedAppActivity.parentEntryIntent(context), openLabel = null)

    @Test
    fun parentMode_startsFromTheLockScreen() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            pick(ParentGrant.PARENT_MODE)
            compose.onNodeWithText(PARENT_MODE_START_LABEL).assertIsNotEnabled()
            compose.typeCode(PARENT_MODE_INPUT_TAG, "4829")
            compose.onNodeWithText(PARENT_MODE_START_LABEL).performScrollTo().performClick()
            waitFor { activity.isFinishing }
            assertTrue(ParentModeManager.isActive(context))
        }
    }

    @Test
    fun theTilePage_endsParentModeThatIsOn() {
        ParentModeManager.startParentMode(context)
        ActivityScenario.launch<LockedAppActivity>(LockedAppActivity.parentEntryIntent(context)).use {
            waitFor { shows("End Now") }
            compose.onNodeWithText("End Now").performScrollTo().performClick()
            waitFor { !ParentModeManager.isActive(context) }
        }
    }

    @Test
    fun aTypedPinDoesNotWaitForTheNextPerson() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            pick(ParentGrant.PASS_15)
            compose.typeCode(PARENT_MODE_INPUT_TAG, "4829")
            compose.onNodeWithText(ParentGrant.PASS_15.button).assertIsEnabled()
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitFor { shows(ParentGrant.PASS_15.button) }
            compose.onNodeWithText(ParentGrant.PASS_15.button).assertIsNotEnabled()
        }
    }

    @Test
    fun theRightPinAlsoEndsAStudySprint_soTheLockDoesNotComeBack() {
        runBlocking { GameLockoutCoordinator.startStudySprint(context, 30) }
        ActivityScenario.launch<LockedAppActivity>(lockScreen("Time is up")).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            enterPin("4829")
            waitFor { activity.isFinishing }
        }
        assertTrue(runBlocking { dao.getActiveTimers() }.none { it.timerType == "STUDY_SPRINT" })
        assertEquals(1, passes().size)
    }

    @Test
    fun whenTheBreakIsOver_theScreenSaysSo() {
        runBlocking {
            val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!
            val now = TrustedTimeClock.now(context = context).trustedUtcMs
            GameLockoutCoordinator.persistCooldownTimer(dao, rule.copy(cooldownMinutes = 1), now, SystemClock.elapsedRealtime())
        }
        ActivityScenario.launch<LockedAppActivity>(lockScreen("This app is taking a break.")).use {
            waitFor { shows("Time for a short break") }
            assertFalse("one reason, not two", shows("This app is taking a break."))
            ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
            waitFor { shows("is Ready Again") && shows("Open") }
            assertFalse(shows(ParentGrant.PASS_15.chip))
        }
    }
}

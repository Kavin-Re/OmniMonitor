package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.ui.components.StatusTone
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
import org.robolectric.annotation.Config

/** What a child and a parent see on the shared phone, and the actions within reach of the thumb. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ParentConsoleTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val minute = 60_000L

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: () -> Boolean) = compose.waitUntil(30_000) { what() }

    private fun budgetMs() = runBlocking {
        GrantsLedger.allowance(
            context, dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!, TrustedTimeClock.now(context = context).trustedUtcMs
        ).effectiveBudgetMs
    }

    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun gateIsOpen() = compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty()

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 45 * minute))
        }
    }

    @Test
    fun theChildsPage_hasNothingOfTheConsole() {
        compose.setContent { ChildHomeScreen() }
        waitFor { shows("45m left") }
        for (text in listOf("Time Left Today", "How Time Was Spent", PARENT_DOOR_LABEL)) assertTrue(text, shows(text))
        for (text in listOf(
            "Overview", "Rules", "Guard", "Setup", "Backup", "Needs Attention", "were off", "Add Extra", "Remove", "uninstall"
        )) assertFalse(text, shows(text))
    }

    @Test
    fun theDoor_opensTheConsoleOrParentMode_withOneCode() {
        compose.setContent { ChildHomeScreen() }
        compose.onNodeWithText(PARENT_DOOR_LABEL).performClick()
        compose.typeCode(PARENT_DOOR_INPUT_TAG, "1111")
        compose.onNodeWithText("Open Console").performScrollTo().performClick()
        waitFor { shows("That PIN did not match") }
        assertFalse(OwnerSession.isActive())
        compose.typeCode(PARENT_DOOR_INPUT_TAG, "4829")
        compose.onNodeWithText("Open Console").performScrollTo().performClick()
        waitFor { OwnerSession.isActive() }

        OwnerSession.clear()
        waitFor { !shows("For Parents") }
        compose.onNodeWithText(PARENT_DOOR_LABEL).performClick()
        compose.typeCode(PARENT_DOOR_INPUT_TAG, "4829")
        compose.onNodeWithText(PARENT_MODE_START_LABEL).performScrollTo().performClick()
        waitFor { ParentModeManager.isActive(context) }
        assertFalse("limits are paused, the settings stay closed", OwnerSession.isActive())
        waitFor { shows("End Parent Mode") }
        compose.onNodeWithText("End Parent Mode").performScrollTo().performClick()
        waitFor { !ParentModeManager.isActive(context) }
    }

    @Test
    fun extraTimeFromTheOverview_showsTodaysUseFirst_andNeedsThePinOnce() {
        compose.setContent { LockoutRoute(usageAccessGranted = true) }
        waitFor { shows("45m left") }
        compose.onNodeWithText("+15m").performClick()
        waitFor { shows("Add 15m Today?") && shows("Used today: nothing yet") }
        assertFalse(gateIsOpen())
        inDialog("Add 15m").performClick()
        waitFor { gateIsOpen() }
        assertEquals(45 * minute, budgetMs())
        compose.typeCode(OWNER_GATE_INPUT_TAG, "4829")
        inDialog("Unlock").performClick()
        waitFor { budgetMs() == 60 * minute && shows("Added 15m.") }

        // The choice of another time leads to the same look at today's use.
        compose.onNodeWithText("Choose Time").performClick()
        inDialog("45m").performClick()
        inDialog("Continue").performClick()
        waitFor { shows("Add 45m Today?") }
        inDialog("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(60 * minute, budgetMs())
    }

    @Test
    fun theOtherQuickActions_needThePinToo() {
        compose.setContent { LockoutRoute(usageAccessGranted = true) }
        waitFor { shows("45m left") }
        for (action in listOf("Pause Games", "Parent Mode").filter { shows(it) }) {
            compose.onNodeWithText(action).performClick()
            waitFor { gateIsOpen() }
            inDialog("Cancel").performClick()
            waitFor { !gateIsOpen() }
        }
        assertFalse(ParentModeManager.isActive(context))
        assertFalse(runBlocking {
            GrantsLedger.allowance(context, dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!, TrustedTimeClock.now(context = context).trustedUtcMs).lockNow
        })
    }

    @Test
    fun onlyOneWarningIsOpen_andTheOthersAreOneTapAway() {
        compose.setContent {
            AttentionStrip(listOf(AttentionItem("First") { Text("one") }, AttentionItem("Second") { Text("two") }))
        }
        assertTrue(shows("Needs Attention • 2") && shows("one"))
        assertFalse(shows("Second"))
        compose.onNodeWithText("Show 1 More").performClick()
        assertTrue(shows("two"))
    }

    @Test
    fun theTopCard_answersInPlainWords() {
        fun text(status: GuardStatus, usedMin: Int = 15, forChild: Boolean = false) =
            TimeToday(status, usedMin * minute, 60 * minute, 0, false, 0L).heroText(forChild, java.time.ZoneId.of("UTC"))
        val open = text(GuardStatus.Available(45 * minute))
        assertEquals("Limits on" to "45m left", open.pill to open.headline)
        assertEquals("15m used of 60m today", open.detail)
        assertEquals("Limits off", text(GuardStatus.Paused).pill)
        assertEquals("Open", text(GuardStatus.Paused, forChild = true).pill)
        assertEquals("No time left today", text(GuardStatus.Exhausted(3_600_000L, false), 60).headline)
        val childDone = text(GuardStatus.Exhausted(3_600_000L, false), 60, forChild = true)
        assertEquals("That's all for today" to StatusTone.INFO, childDone.headline to childDone.tone)
    }

    @Test
    fun theUsedToday_linesAddUpToTheTotal() {
        fun app(name: String, minutes: Int, where: String = "App") = AppTimeSummary(name, minutes * minute, 1, 0f, where)
        val report = UsageBreakdownReport(
            56 * minute, listOf(app("a", 30), app("b", 15, "Chrome • youtube.com"), app("c", 6), app("d", 3), app("e", 2)), emptyList(), emptyMap()
        )
        val lines = report.usedTodayLines({ it.uppercase() })
        assertEquals(listOf("A", "B (Chrome)", "C", "2 more"), lines.map { it.name })
        assertEquals(report.totalMs, lines.sumOf { it.ms })
    }

    @Test
    fun theSessionStaysOpenWhileItIsUsed_butNotForEver() {
        val start = SystemClock.elapsedRealtime()
        OwnerSession.open(start)
        for (minutes in 1..9) OwnerSession.onTouched(start + minutes * minute)
        assertTrue(OwnerSession.isActive(start + 9 * minute + 30_000L))
        OwnerSession.onTouched(start + 9 * minute + 50_000L)
        assertFalse(OwnerSession.isActive(start + OwnerSession.MAX_MS))
        OwnerSession.open(start)
        OwnerSession.onTouched(start + OwnerSession.TTL_MS + 1)
        assertFalse("a late touch does not open it again", OwnerSession.isActive(start + OwnerSession.TTL_MS + 1))
    }

    @Test
    fun theWindowStaysSecure_untilTheLastPartThatNeedsItIsGone() {
        var first by mutableStateOf(true)
        var second by mutableStateOf(true)
        compose.setContent {
            SecureWindowEffect(first)
            if (second) SecureWindowEffect(true)
        }
        fun isSecure(): Boolean {
            compose.waitForIdle()
            return compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        assertTrue(isSecure())
        second = false
        assertTrue(isSecure())
        first = false
        assertFalse(isSecure())
    }

    @Test
    fun aBlockedSettingsPage_neverTellsHowToRemoveTheApp() {
        val hints = listOf("uninstall", "remove", "turn", "delete", "force")
        for (surface in GuardSurface.entries) {
            assertNull(surface.name, hints.firstOrNull { it in surface.explanation.lowercase() })
        }
    }
}

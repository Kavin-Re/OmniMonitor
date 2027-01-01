package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.performScrollToNode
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

    private fun waitFor(what: () -> Boolean) = compose.waitOnMain(30_000) { what() }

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
    fun theDoor_asksOnlyForThePin_andOpensTheConsole() {
        compose.setContent { ChildHomeScreen() }
        compose.onNodeWithText(PARENT_DOOR_LABEL).performClick()
        waitFor { shows(PARENT_DOOR_TITLE) }
        for (text in listOf("Parent Mode", "Console", "Add time")) assertFalse(text, shows(text))
        compose.typeCode(PARENT_DOOR_INPUT_TAG, "1111")
        inDialog("Continue").performClick()
        waitFor { shows("That PIN did not match") }
        assertFalse(OwnerSession.isActive())
        compose.typeCode(PARENT_DOOR_INPUT_TAG, "4829")
        inDialog("Continue").performClick()
        waitFor { OwnerSession.isActive() }
    }

    @Test
    fun parentModeCanBeEndedOnTheChildsPage() {
        ParentModeManager.startParentMode(context)
        compose.setContent { ChildHomeScreen() }
        waitFor { shows("End Parent Mode") }
        compose.onNodeWithText("End Parent Mode").performScrollTo().performClick()
        waitFor { !ParentModeManager.isActive(context) }
    }

    private fun openMoreOptions() {
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 2) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("More options"))
        compose.onNodeWithText("More options").performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Use These Night Hours"))
    }

    @Test
    fun weekendsOnly_hidesEveryControlForADailyTime() {
        fun saveWeekends(on: Boolean) = runBlocking {
            dao.upsertRule(dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!.copy(weekendOnly = on))
        }
        openMoreOptions()
        waitFor { shows("Limit per day") }
        saveWeekends(true)
        waitFor { !shows("Limit per day") && shows("Play time: weekends only") }
        assertFalse(compose.onAllNodesWithText("Use 45m Every Day").fetchSemanticsNodes().isNotEmpty())
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Weekends only"))
        for (minutes in listOf("30m", "1h 30m")) compose.onAllNodesWithText(minutes).assertCountEquals(0)
        saveWeekends(false)
        waitFor { compose.onAllNodesWithText("30m").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun install(pkg: String, label: String, game: Boolean) {
        val info = android.content.pm.PackageInfo().apply {
            packageName = pkg
            applicationInfo = android.content.pm.ApplicationInfo().apply {
                packageName = pkg
                enabled = true
                nonLocalizedLabel = label
                flags = android.content.pm.ApplicationInfo.FLAG_INSTALLED
                category = if (game) android.content.pm.ApplicationInfo.CATEGORY_GAME else android.content.pm.ApplicationInfo.CATEGORY_UNDEFINED
            }
        }
        val packages = org.robolectric.Shadows.shadowOf(context.packageManager)
        packages.installPackage(info)
        val main = android.content.ComponentName(pkg, "$pkg.Main")
        packages.addActivityIfNotPresent(main)
        packages.addIntentFilterForActivity(
            main, android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply { addCategory(android.content.Intent.CATEGORY_LAUNCHER) }
        )
    }

    private fun separateLimits() = runBlocking {
        dao.getAllRules().filter { it.ruleId != GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID }.associate { rule ->
            (rule.name to rule.dailyBudgetMs / minute) to dao.getMembersForRule(rule.ruleId).filter { !it.excluded }.map { it.packageName }.toSet()
        }
    }

    /** The apps are read in the background, so the row may arrive a moment after the page. */
    private fun scrollInDialog(text: String) = waitFor {
        runCatching { compose.onNode(hasScrollToNodeAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText(text)) }.isSuccess
    }

    @Test
    fun aSeparateLimit_isSavedWithItsApps_andCanBeChanged() {
        install("com.example.chess", "Chess Club", game = true)
        install("com.example.racer", "Racer", game = true)
        install("com.example.sketch", "Sketch Notes", game = false)
        OwnerSession.open()
        openMoreOptions()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("New Separate Limit"))
        compose.onNodeWithText("New Separate Limit").performClick()
        waitFor { shows("Choose at Least One App") }
        compose.onNodeWithText("Choose at Least One App").assertIsNotEnabled()
        // Any app can be chosen, not only a game.
        for (app in listOf("Chess Club", "Sketch Notes")) {
            scrollInDialog(app)
            inDialog(app).performClick()
        }
        inDialog("Save: 20m for 2 Apps").performClick()
        waitFor { separateLimits() == mapOf(("Chess Club and 1 more" to 20L) to setOf("com.example.chess", "com.example.sketch")) }

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Change Apps or Time"))
        waitFor { shows("Chess Club, Sketch Notes") }
        compose.onNodeWithText("Change Apps or Time").performScrollTo().performClick()
        waitFor { shows("Save: 20m for 2 Apps") }
        scrollInDialog("30m")
        inDialog("30m").performClick()
        scrollInDialog("Sketch Notes")
        inDialog("Sketch Notes").performClick()
        inDialog("Save: 30m for 1 App").performClick()
        waitFor { separateLimits() == mapOf(("Chess Club and 1 more" to 30L) to setOf("com.example.chess")) }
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

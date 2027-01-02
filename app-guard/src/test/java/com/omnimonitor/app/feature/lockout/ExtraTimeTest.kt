package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Giving time on the lock screen: what is shown first, and what one code then does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ExtraTimeTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val minute = 60_000L

    private fun now() = TrustedTimeClock.now(context = context).trustedUtcMs

    private fun rule() = runBlocking { dao.getRule(pool)!! }

    private fun allowance() = runBlocking { GrantsLedger.allowance(context, rule(), now()) }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: () -> Boolean) = compose.waitOnMain(30_000) { what() }

    private fun played(pkg: String, minutes: Int, source: String = "TICK") = runBlocking {
        val key = LockPolicyEngine.computeCycleKey(now(), rule().zoneId, rule().resetHour)
        dao.insertUsageJournal(LockUsageJournalEntity(0, pool, key, pkg, 0, "runtime", 0L, minutes * minute, minutes * minute, source, now()))
    }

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
    fun whatWasPlayedTooMuch_doesNotEatTheExtraTime() {
        val before = allowance()
        assertEquals(15, ExtraTime.minutesToGrant(before, 45 * minute, 15))
        assertEquals("20 minutes over the limit", 35, ExtraTime.minutesToGrant(before, 65 * minute, 15))
        assertEquals("a started minute counts", 16, ExtraTime.minutesToGrant(before, 45 * minute + 1, 15))
    }

    @Test
    fun theDayHasAMost_andItIsSaid() = runBlocking {
        repeat(2) { assertFalse(ExtraTime.add(context, pool, 120, "test").isFull) }
        assertTrue(ExtraTime.add(context, pool, 15, "test").isFull)
        assertEquals(ExtraTime.FULL, applyGrant(context, pool, "game", ParentGrant.ADD_15, "test"))
    }

    private fun lockScreen(pkg: String = "com.example.racer") = Intent(context, LockedAppActivity::class.java)
        .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, pkg)
        .putExtra(LockedAppActivity.EXTRA_REASON, "Time is up")
        .putExtra(LockedAppActivity.EXTRA_RULE_ID, pool)

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    private fun openDoor(pin: String = "4829") {
        waitFor { shows(PARENT_DOOR_LABEL) }
        tap(PARENT_DOOR_LABEL)
        waitFor { shows(PARENT_DOOR_TITLE) }
        compose.typeCode(PARENT_DOOR_INPUT_TAG, pin)
        tap("Continue")
    }

    /** Words that tell a child what could be had. None of them may be readable before the PIN. */
    private val offers = listOf("Parent Mode", "Quick Pass", "+15", "+30", "Extra Time", "Only ", "Unlock", "Pause", "Until I", "60m")

    private fun offersNothing(where: String) = offers.forEach { assertFalse("$where: $it", shows(it)) }

    @Test
    fun noChildPage_tellsWhatAParentCouldGive_notEvenBehindTheDoor() {
        val youtube = "com.google.android.youtube"
        val pages = mapOf(
            "lock" to lockScreen(),
            "web lock" to lockScreen("webgame:poki.com"),
            "question" to lockScreen().putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, true).putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40),
            "shared app" to lockScreen(youtube).putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
                .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40),
            "shared app at zero" to lockScreen(youtube).putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
                .putExtra(LockedAppActivity.EXTRA_SHARED_ZERO_BUDGET, true)
        )
        for ((name, intent) in pages) ActivityScenario.launch<LockedAppActivity>(intent).use {
            waitFor { shows(PARENT_DOOR_LABEL) && (shows("Go Home") || shows("Not Now")) }
            offersNothing(name)
            compose.onAllNodesWithTag(keyTag(PARENT_DOOR_INPUT_TAG, 4)).assertCountEquals(0)
            tap(PARENT_DOOR_LABEL)
            waitFor { shows(PARENT_DOOR_TITLE) }
            offersNothing("$name, door")
            tap("Back")
            waitFor { shows(PARENT_DOOR_LABEL) }
        }
    }

    @Test
    fun behindTheDoor_extraTimeComesAfterTodaysUse() {
        played("com.example.bricks", 30)
        played("webgame:youtube.com", 15, UsageSessionAggregator.encodeSource("TICK", "Chrome", "youtube.com"))
        ActivityScenario.launch<LockedAppActivity>(lockScreen()).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            openDoor()
            waitFor { shows("Who Is the Phone For Now?") }
            tap("Add Extra Time Today")
            waitFor { shows("Used today: 45m") && shows("com.example.bricks") && shows("(Browser)") }
            assertTrue(shows("Tomorrow's limit stays the same."))
            assertEquals("nothing is given yet", 45 * minute, allowance().effectiveBudgetMs)
            tap(SEE_WHEN_AND_WHERE)
            waitFor { shows("When & Where") }
            assertFalse(activity.isFinishing)
            scenario.onActivity { org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss() }
            tap("Add 15 Minutes")
            waitFor { activity.isFinishing }
        }
        assertEquals(60 * minute, allowance().effectiveBudgetMs)
        assertEquals("the saved limit stays", 45 * minute, rule().dailyBudgetMs)
        assertTrue("no pass", runBlocking { dao.getActiveTimers() }.isEmpty())
    }

    @Test
    fun aParentPicksWhoThePhoneIsFor_andOnlyThisAppOpensOnlyThat() {
        val youtube = "com.google.android.youtube"
        val intent = lockScreen(youtube).putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
            .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40)
        ActivityScenario.launch<LockedAppActivity>(intent).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            openDoor()
            waitFor { shows("For me") && shows("For my child") }
            assertTrue(shows("Pauses non-game limits and web filter.") && shows("All other limits stay on."))
            tap("Only ${youtubeLabel(activity)}")
            waitFor { shows("How long do you need it?") }
            tap("30m")
            compose.onNode(androidx.compose.ui.test.hasText("Open ", substring = true)).performScrollTo().performClick()
            waitFor { activity.isFinishing }
        }
        val session = SharedAppSessionManager.getActiveAdultSession(context)!!
        assertEquals(youtube to AdultSessionDuration.MIN_30, session.targetKey to session.duration)
        assertFalse(ParentModeManager.isActive(context))
    }

    private fun youtubeLabel(activity: LockedAppActivity): String = runCatching {
        activity.packageManager.run { getApplicationLabel(getApplicationInfo("com.google.android.youtube", 0)).toString() }
    }.getOrDefault("com.google.android.youtube")

    @Test
    fun leavingThePhone_closesTheDoorAgain() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen()).use { scenario ->
            openDoor()
            waitFor { shows("For my child") }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitFor { shows("Go Home") }
            offersNothing("after coming back")
            tap(PARENT_DOOR_LABEL)
            waitFor { shows(PARENT_DOOR_TITLE) }
            offersNothing("the PIN is asked again")
        }
    }

    @Test
    fun aChildPlansOneVisit_notAllTheTimeThatIsLeft() {
        assertEquals(listOf(5, 15, 30), visitLengths(45))
        assertEquals(listOf(5, 15), visitLengths(30))
        assertEquals(emptyList<Int>(), visitLengths(5))
    }

    @Test
    fun aWrongCode_opensNothing_andTheKeyboardIsOnlyForOtherCodes() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen()).use {
            openDoor("1111")
            waitFor { shows("That PIN did not match") }
            offersNothing("wrong code")
            tap(USE_KEYBOARD_LABEL)
            compose.onAllNodesWithTag(keyTag(PARENT_DOOR_INPUT_TAG, 4)).assertCountEquals(0)
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
            tap(USE_NUMBER_KEYS_LABEL)
            compose.onAllNodesWithTag(keyTag(PARENT_DOOR_INPUT_TAG, 4)).assertCountEquals(1)
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        }
    }

    @Test
    fun useBrowserNormally_opensATabInTheSameBrowser() {
        UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "poki.com")
        ActivityScenario.launch<LockedAppActivity>(lockScreen("webgame:poki.com")).use { scenario ->
            waitFor { shows(BROWSE_NORMALLY_LABEL) }
            tap(BROWSE_NORMALLY_LABEL)
            scenario.onActivity {
                assertTrue(it.isFinishing)
                val tab = shadowOf(it).nextStartedActivity
                assertEquals(Intent.ACTION_VIEW, tab.action)
                assertEquals("com.android.chrome", tab.`package`)
                assertTrue(tab.getBooleanExtra(android.provider.Browser.EXTRA_CREATE_NEW_TAB, false))
            }
        }
    }

    @Test
    fun anAppHasNoBrowserButton_butTheQuestionBeforeAWebGameHas() {
        ActivityScenario.launch<LockedAppActivity>(lockScreen()).use {
            waitFor { shows("Go Home") }
            assertFalse(shows(BROWSE_NORMALLY_LABEL))
        }
        val question = lockScreen("webgame:poki.com").putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, true)
            .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 40).putExtra(LockedAppActivity.EXTRA_BUDGET_MINUTES, 60)
        ActivityScenario.launch<LockedAppActivity>(question).use { waitFor { shows(BROWSE_NORMALLY_LABEL) } }
    }

    @Test
    fun aPageThatIsBeingLeft_doesNotLockAgain_butOneThatStaysDoes() {
        fun see(address: String, at: Long) = UrlBarGamingWatcher.inspectUrlText("com.android.chrome", address, elapsedMs = at)
        see("poki.com", 1_000L)
        UrlBarGamingWatcher.onPageLeft("com.android.chrome", 1_500L)
        see("poki.com", 1_800L)
        assertEquals(null, UrlBarGamingWatcher.openPage(1_900L))
        see("google.com", 2_200L)
        assertEquals(null, UrlBarGamingWatcher.openPage(9_000L))

        UrlBarGamingWatcher.onPageLeft("com.android.chrome", 10_000L)
        see("poki.com", 10_500L)
        assertEquals(null, UrlBarGamingWatcher.openPage(10_600L))
        assertEquals("poki.com", UrlBarGamingWatcher.openPage(12_100L)?.matchedDomain)
    }
}

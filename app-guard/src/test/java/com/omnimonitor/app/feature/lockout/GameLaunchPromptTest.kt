package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock

/** The dialog that shows the time left when a game is opened: when it appears, and what each way out of it does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GameLaunchPromptTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val game = "com.example.racer"
    private val home = "com.example.launcher"
    private val launched = mutableListOf<Intent>()
    private val sentHome = mutableListOf<String>()
    private val originalStarter = BlockerLauncher.starter
    private val originalFallback = BlockerLauncher.fallback
    private lateinit var dao: LockDao
    private var inFront: String? = null

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        BlockerLauncher.starter = { _, intent -> launched += intent }
        BlockerLauncher.fallback = { sentHome += it; true }
        ShadowSettings.setCanDrawOverlays(true)
        dao = AppDatabase.getInstance(context).lockDao()
        addRule(pool, game)
    }

    @After
    fun tearDown() {
        GameLockoutCoordinator.setMindfulPauseEnabled(context, false)
        BlockerLauncher.starter = originalStarter
        BlockerLauncher.fallback = originalFallback
        ShadowSettings.setCanDrawOverlays(false)
    }

    private suspend fun addRule(id: String, vararg apps: String, budgetMin: Long = 60) {
        dao.upsertRule(LockRuleEntity(id, "Rule $id", false, budgetMin * 60_000L, 0L, 0, 240_000L, "UTC", 4, false, true, false, 1L))
        apps.forEach { GameLockoutCoordinator.setAppPoolMembership(context, id, it, true) }
    }

    private suspend fun open(pkg: String, afterMs: Long = 5_000L) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        val events = shadowOf(context.getSystemService(UsageStatsManager::class.java))
        inFront?.let { events.addEvent(it, System.currentTimeMillis() - 2L, Event.ACTIVITY_PAUSED) }
        events.addEvent(pkg, System.currentTimeMillis() - 1L, Event.ACTIVITY_RESUMED)
        inFront = pkg
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private suspend fun tick(afterMs: Long) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private suspend fun usedMs(): Long {
        val key = LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, "UTC", 4)
        return dao.getPoolUsage(pool, key)?.usedMs ?: 0L
    }

    private fun prompts() = launched.filter { it.getBooleanExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, false) }

    // --- When it appears ---

    @Test
    fun oneDialogPerOpening_withTheTimeThatIsLeft() = runBlocking {
        open(home)
        assertTrue(launched.isEmpty())
        open(game)
        repeat(3) { tick(1_500L) }
        val intent = prompts().single()
        assertEquals(game, intent.getStringExtra(LockedAppActivity.EXTRA_PACKAGE_NAME))
        assertEquals(59, intent.getIntExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, -1))
        assertEquals(60, intent.getIntExtra(LockedAppActivity.EXTRA_BUDGET_MINUTES, -1))
    }

    @Test
    fun aSeparateLimit_isTheTimeTheDialogShows_whenItEndsSooner() = runBlocking {
        addRule("custom_1", game, budgetMin = 20)
        open(game)
        val intent = prompts().single()
        assertEquals(20, intent.getIntExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, -1))
        assertEquals(20, intent.getIntExtra(LockedAppActivity.EXTRA_BUDGET_MINUTES, -1))
    }

    @Test
    fun aSharedAppInTwoRules_opensOnePage_withTheSmallerTime() = runBlocking {
        val youtube = "com.google.android.youtube"
        ParentCommandEngine.setLocalParentPin(context, "4829")
        addRule(pool, youtube)
        addRule("custom_1", youtube, budgetMin = 20)
        fun choosers() = launched.filter { it.getBooleanExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, false) }
        open(youtube)
        assertEquals("custom_1" to 20, choosers().single().let {
            it.getStringExtra(LockedAppActivity.EXTRA_RULE_ID) to it.getIntExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, -1)
        })
        launched.clear()
        addRule("custom_1", youtube, budgetMin = 0)
        open(home)
        open(youtube)
        assertTrue(choosers().single().getBooleanExtra(LockedAppActivity.EXTRA_SHARED_ZERO_BUDGET, false))
    }

    @Test
    fun aSeparateLimit_doesNotCountWebsites() = runBlocking {
        val chess = GameLockoutCoordinator.createCustomRule(context, "Chess", 20)
        GameLockoutCoordinator.setAppPoolMembership(context, chess.ruleId, "com.example.chess", true)
        GameLaunchPromptManager.setEnabled(context, false)
        UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "poki.com")
        open("com.android.chrome")
        repeat(4) {
            UrlBarGamingWatcher.inspectUrlText("com.android.chrome", "poki.com")
            tick(5_000L)
        }
        UsageAccumulator.flush(dao)
        val key = LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, chess.zoneId, chess.resetHour)
        assertTrue("the daily limit counts it", usedMs() > 0L)
        assertEquals(0L, dao.getPoolUsage(chess.ruleId, key)?.usedMs ?: 0L)
    }

    @Test
    fun aShortSwitchKeepsQuiet() = runBlocking {
        open(game)
        open(home, afterMs = 1_000L)
        open(game, afterMs = 20_000L)
        assertEquals(1, prompts().size)
    }

    @Test
    fun aLongSwitchAsksAgain() = runBlocking {
        open(game)
        open(home, afterMs = 1_000L)
        // No tick in between: the monitor rests on the home screen.
        open(game, afterMs = 31_000L)
        assertEquals(2, prompts().size)
    }

    @Test
    fun noDialogWhenItIsOff_orWhileTimeIsLockedOrGone() = runBlocking {
        fun asks(left: Long = 60_000L, scheduled: Boolean = false, pkg: String = game) =
            GameLaunchPromptManager.shouldShowLaunchPrompt(context, pkg, left, scheduled, 1_000L)
        assertTrue(asks())
        assertFalse(asks(left = 0L))
        assertFalse(asks(scheduled = true))
        assertFalse(asks(pkg = "com.google.android.youtube"))
        GameLaunchPromptManager.setEnabled(context, false)
        assertFalse(asks())
        open(game)
        assertTrue(launched.isEmpty())
    }

    @Test
    fun aDialogThatAndroidDrops_neverSendsTheUserHome() = runBlocking {
        BlockerLauncher.starter = { _, _ -> throw SecurityException("background start") }
        open(game)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(sentHome.isEmpty())
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun withoutAnyWayToShowIt_nothingIsStarted() = runBlocking {
        ShadowSettings.setCanDrawOverlays(false)
        open(game)
        assertTrue(launched.isEmpty())
        assertTrue(sentHome.isEmpty())
    }

    @Test
    fun theLockScreenOfAnotherRuleIsNotReplaced() = runBlocking {
        addRule("z_custom", game, budgetMin = 0)
        GameLockoutCoordinator.setAppPoolMembership(context, "z_custom", game, true)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 1 to "" }
        open(game)
        assertTrue(prompts().isEmpty())
    }

    @Test
    fun theMindfulPauseShowsTheTimeInstead() = runBlocking {
        GameLockoutCoordinator.setMindfulPauseEnabled(context, true)
        open(game)
        tick(1_500L)
        val pause = launched.single()
        assertTrue(pause.getBooleanExtra(LockedAppActivity.EXTRA_MINDFUL_PAUSE, false))
        assertEquals(60, pause.getIntExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, -1))
    }

    @Test
    fun aFloatingVideoWindowWasNotOpenedJustNow() = runBlocking {
        UrlBarGamingWatcher.pictureInPicturePackages = setOf(game)
        open(game)
        assertTrue(launched.isEmpty())
        tick(1_500L)
        val day = UsageSessionAggregator.today(dao, dao.getRule(pool)!!, TrustedTimeClock.now(context = context).trustedUtcMs)
        assertEquals("Picture-in-Picture", day.appSummaries.single().whereLabel)
    }

    @Test
    fun anAdultSessionIsNotInterrupted() = runBlocking {
        SharedAppSessionManager.startAdultSession(context, "com.google.android.youtube", AdultSessionDuration.MIN_15)
        open(game)
        assertTrue(launched.isEmpty())
    }

    @Test
    fun timeStopsWhileTheDialogIsOpen_butNotForEver() = runBlocking {
        open(game)
        tick(1_500L)
        val before = usedMs()
        assertTrue(before > 0L)
        GameLaunchPromptManager.onPromptVisible(game)
        repeat(5) { tick(5_000L) }
        assertEquals(before, usedMs())
        tick(40_000L)
        assertTrue("an open dialog must not give free play", usedMs() > before)
        GameLaunchPromptManager.onPromptHidden()
        val after = usedMs()
        tick(1_500L)
        assertEquals(after + 1_500L, usedMs())
    }

    // --- The ways out ---

    private fun dialog(remaining: Int = 42) = Intent(context, LockedAppActivity::class.java)
        .putExtra(LockedAppActivity.EXTRA_RULE_ID, pool)
        .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, game)
        .putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, true)
        .putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, remaining)
        .putExtra(LockedAppActivity.EXTRA_BUDGET_MINUTES, 60)

    private fun asksAgain() = GameLaunchPromptManager.shouldShowLaunchPrompt(
        context, game, 60_000L, false, android.os.SystemClock.elapsedRealtime() + GameLaunchPromptManager.DECLINE_SETTLE_MS
    )

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theDialogIsNoLockScreen() {
        ActivityScenario.launch<LockedAppActivity>(dialog()).use {
            compose.onNodeWithContentDescription("42 minutes left of your 60 minutes today").assertIsDisplayed()
            compose.onNodeWithText(game).assertIsDisplayed()
            for (text in listOf("is Resting", "Saved for Later", "Quick Pass", "Rule:")) assertFalse(text, shows(text))
        }
    }

    @Test
    fun continue_opensTheGameWithoutAskingAgain() {
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            assertEquals(game, GameLaunchPromptManager.packageBehindPrompt())
            compose.onNodeWithText("Play (42m left)").performScrollTo().performClick()
            scenario.onActivity {
                assertTrue(it.isFinishing)
                assertNull("the game below must stay open", shadowOf(it).nextStartedActivity)
            }
        }
        assertNull(GameLaunchPromptManager.packageBehindPrompt())
        assertFalse(asksAgain())
    }

    @Test
    fun keepFocus_goesHome_andTheNextOpeningAsksAgain() {
        GameLaunchPromptManager.markAcknowledged(game)
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            compose.onNodeWithText("Not Now").performScrollTo().performClick()
            scenario.onActivity {
                assertTrue(it.isFinishing)
                assertTrue(shadowOf(it).nextStartedActivity.hasCategory(Intent.CATEGORY_HOME))
            }
        }
        assertFalse(
            "the game may still be visible for a moment",
            GameLaunchPromptManager.shouldShowLaunchPrompt(context, game, 60_000L, false)
        )
        assertTrue(asksAgain())
    }

    @Test
    fun back_isTheSameAsKeepFocus() {
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
                assertTrue(it.isFinishing)
                assertTrue(shadowOf(it).nextStartedActivity.hasCategory(Intent.CATEGORY_HOME))
            }
        }
        assertTrue(asksAgain())
    }

    @Test
    fun theHomeGesture_leavesNoOldDialogBehind() {
        GameLaunchPromptManager.markAcknowledged(game)
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(activity.isFinishing)
        }
        assertTrue(asksAgain())
    }

    @Test
    fun splitScreen_doesNotCloseTheOtherApp() {
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            scenario.onActivity {
                @Suppress("DEPRECATION")
                it.onMultiWindowModeChanged(true)
                assertTrue(it.isFinishing)
                assertNull(shadowOf(it).nextStartedActivity)
            }
        }
        assertFalse(asksAgain())
    }

    @Test
    fun aLockThatArrivesMeanwhile_replacesTheDialog() {
        ActivityScenario.launch<LockedAppActivity>(dialog()).use { scenario ->
            val lock = Intent(context, LockedAppActivity::class.java)
                .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, game)
                .putExtra(LockedAppActivity.EXTRA_REASON, "Time is up")
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, lock) }
            compose.waitOnMain(10_000) { shows("Time is up") && shows("Go Home") }
            assertFalse(shows("Play ("))
        }
    }

    @Test
    fun theLastMinuteIsNotRoundedToZero() {
        assertEquals("<1m", TimeLeft(0, 60).short)
        assertEquals(1f, TimeLeft(75, 60).fraction)
        assertEquals("of your 75m today", TimeLeft(75, 60).ofLimit)
    }
}

package com.omnimonitor.app.feature.lockout

import android.app.AppOpsManager
import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockScreenTest {
    @get:Rule val state = GuardStateRule()

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L // 08:00 UTC
    private val hour = 3_600_000L
    private val rule = LockRuleEntity("games", "Evening games", true, hour, 0L, 15, 240_000L, "UTC", 4, false, true, false, 1L)
    private val originalStarter = BlockerLauncher.starter
    private val originalFallback = BlockerLauncher.fallback

    @Before
    fun setUp() {
        android.os.SystemClock.setCurrentTimeMillis(now)
        GameLockoutCoordinator.drillModeEnabled = false
        BlockerLauncher.fallback = { true }
        ProtectionHeartbeat.resetForTest()
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        BlockerLauncher.fallback = originalFallback
        GameLockoutCoordinator.drillModeEnabled = false
        ProtectionHeartbeat.resetForTest()
        PrivilegedShellExecutor.testExecutor = null
        ShadowSettings.setCanDrawOverlays(false)
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun pauseIntent() = Intent(context, LockedAppActivity::class.java)
        .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, "game.a")
        .putExtra(LockedAppActivity.EXTRA_MINDFUL_PAUSE, true)

    @Test
    fun everyMindfulPauseCountsDownFromTen() {
        ActivityScenario.launch<LockedAppActivity>(pauseIntent()).use { scenario ->
            compose.onNodeWithText("Open in 10s").assertIsNotEnabled()
            compose.mainClock.advanceTimeBy(11_000L)
            compose.onNodeWithText("Open").assertIsEnabled()
            scenario.onActivity {
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, pauseIntent())
            }
            compose.onNodeWithText("Open in 10s").assertIsNotEnabled()
            compose.mainClock.advanceTimeBy(11_000L)
            compose.onNodeWithText("Open").assertIsEnabled()
        }
    }

    @Test
    fun theLockScreenNamesTheRuleAndWhenItResets() {
        runBlocking {
            val dao = AppDatabase.getInstance(context).lockDao()
            dao.upsertRule(rule)
            val key = LockPolicyEngine.computeCycleKey(now, "UTC", 4)
            dao.upsertPoolUsage(LockPoolUsageEntity("games", key, LockPolicyEngine.UNION_PACKAGE, -1, 2 * hour, true, now))
        }
        val intent = Intent(context, LockedAppActivity::class.java)
            .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, "game.a")
            .putExtra(LockedAppActivity.EXTRA_RULE_ID, "games")
        ActivityScenario.launch<LockedAppActivity>(intent).use {
            compose.waitOnMain(10_000L) {
                compose.onAllNodesWithText("Rule: Evening games", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Today's 60 minutes are used up. Opens again", substring = true).assertExists()
            // The page closes the matter. It does not send the child to ask for more.
            compose.onNodeWithText("ask a parent", substring = true).assertDoesNotExist()
        }
    }

    private fun explain(
        usedMs: Long = 0L,
        rule: LockRuleEntity = this.rule,
        timers: List<LockTimerEntity> = emptyList(),
        schedules: List<LockScheduleWindow> = emptyList(),
        lockNowUntil: Long? = null
    ) = LockExplanation.explain(
        rule, RuleAllowance("today", rule.dailyBudgetMs, lockNowUntilUtc = lockNowUntil), usedMs, timers, schedules, now
    )

    private fun timer(type: String, untilUtc: Long) =
        LockTimerEntity(type, "games", "*", -1, type, now, untilUtc, 0L, "t", true)

    @Test
    fun theCauseThatEndsLastIsShown() {
        assertNull(explain())
        val reset = LockPolicyEngine.nextResetUtcMs(now, "UTC", 4)
        val cooldown = timer("COOLDOWN", now + 60_000L)
        assertEquals(now + 60_000L, explain(timers = listOf(cooldown))!!.untilUtc)
        assertEquals(reset, explain(usedMs = hour, timers = listOf(cooldown))!!.untilUtc)
        assertEquals("Paused by a parent", explain(lockNowUntil = now + 1)!!.cause)
        assertNull(explain(rule = rule.copy(dailyBudgetMs = 0L))!!.untilUtc)
    }

    @Test
    fun anOvernightScheduleEndsOnTheRightDay() {
        val minuteNow = ((now / 60_000L) % 1440).toInt()
        val window = LockScheduleWindow("sleep", "Night", minuteNow - 1, minuteNow - 60, enabled = true)
        assertEquals(now + (1440 - 60) * 60_000L, explain(schedules = listOf(window))!!.untilUtc)
        val ending = window.copy(startMinuteOfDay = minuteNow + 60, endMinuteOfDay = minuteNow + 30)
        assertEquals(now + 30 * 60_000L, explain(schedules = listOf(ending))!!.untilUtc)
    }

    @Test
    fun theResetTimeNamesTheDay() {
        val zone = java.time.ZoneId.of("UTC")
        assertEquals("Opens again today at 09:00.", LockExplanation("r", "c", now + hour).opensAgain(now, zone))
        assertEquals("Opens again tomorrow at 08:00.", LockExplanation("r", "c", now + 24 * hour).opensAgain(now, zone))
        assertEquals("A parent can open it again.", LockExplanation("r", "c", null).opensAgain(now, zone))
    }

    private fun selfTest() = runBlocking { LockSelfTest.run(context, stepLimitMs = 200L) }

    private fun allowUsageAccess(allowed: Boolean) = shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
        AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName,
        if (allowed) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED
    )

    @Test
    fun selfTestReportsWhatIsMissing() {
        GameLockoutCoordinator.drillModeEnabled = true
        assertEquals(LockSelfTestResult.PRACTICE_MODE, selfTest())
        GameLockoutCoordinator.drillModeEnabled = false
        allowUsageAccess(false)
        assertEquals(LockSelfTestResult.NO_USAGE_ACCESS, selfTest())
        allowUsageAccess(true)
        assertEquals(LockSelfTestResult.NO_LOCK_PERMISSION, selfTest())
        ShadowSettings.setCanDrawOverlays(true)
        assertEquals(LockSelfTestResult.MONITOR_NOT_RUNNING, selfTest())
        ProtectionHeartbeat.beat(context)
        BlockerLauncher.starter = { _, _ -> }
        assertEquals(LockSelfTestResult.LOCK_SCREEN_BLOCKED, selfTest())
    }

    @Test
    fun selfTestPassesWhenTheLockScreenOpens() {
        allowUsageAccess(true)
        ShadowSettings.setCanDrawOverlays(true)
        ProtectionHeartbeat.beat(context)
        var scenario: ActivityScenario<LockedAppActivity>? = null
        BlockerLauncher.starter = { _, intent -> scenario = ActivityScenario.launch(intent) }
        assertEquals(LockSelfTestResult.PASSED, selfTest())
        compose.onNodeWithText("The lock works").assertExists()
        scenario!!.close()
    }
}

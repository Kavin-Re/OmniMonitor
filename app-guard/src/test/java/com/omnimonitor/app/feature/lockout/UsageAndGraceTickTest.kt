package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.appwidget.AppWidgetManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardWidgetProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omniguard.app.R
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.time.Duration
import kotlinx.coroutines.flow.first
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

/** Real ticks with a game on screen: the time to save, the saving of usage, and the refresh of the widget. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageAndGraceTickTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val game = "game.a"
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val originalStarter = BlockerLauncher.starter

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        BlockerLauncher.starter = { _, _ -> }
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        GameLaunchPromptManager.setEnabled(context, false)
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        setLimit(60)
        GameLockoutCoordinator.setAppPoolMembership(context, pool, game, true)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        ShadowSettings.setCanDrawOverlays(false)
    }

    private suspend fun setLimit(minutes: Int, enabled: Boolean = true) = dao.upsertRule(
        dao.getRule(pool)!!.copy(enabled = enabled, dailyBudgetMs = minutes * 60_000L, maxSessionMs = 0L, zoneId = "UTC")
    )

    private fun nowUtc() = TrustedTimeClock.now(context = context).trustedUtcMs
    private fun cycleKey() = LockPolicyEngine.computeCycleKey(nowUtc(), "UTC", 4)
    private suspend fun row() = dao.getPoolUsage(pool, cycleKey())
    private suspend fun used(minutes: Int, graceBudget: Int? = null) = dao.upsertPoolUsage(
        LockPoolUsageEntity(pool, cycleKey(), "*", -1, minutes * 60_000L, graceBudget != null, 1L, (graceBudget ?: 0) * 60_000L)
    )

    private suspend fun tick(vararg visible: String, afterMs: Long = 1_500L) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        UrlBarGamingWatcher.interactiveWindowPackages = visible.toSet()
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private val isLocked get() = game in GameLockoutCoordinator.currentlyLockedPackages

    private suspend fun playFor(seconds: Int) = repeat(seconds / 30) { tick(game, afterMs = 30_000L) }

    @Test
    fun extraTimeBringsNewTimeToSave_alsoAfterMorePlay() = runBlocking {
        used(61)
        tick(game)
        assertFalse("the first two minutes to save", isLocked)
        playFor(90)
        assertTrue(isLocked)
        assertEquals(60 * 60_000L, row()!!.saveGraceBudgetMs)

        GrantsLedger.addEarnedTime(context, dao.getRule(pool)!!, 15, nowUtc(), "test")
        playFor(13 * 60)
        assertEquals("the limit is remembered while the game runs", 60 * 60_000L, row()!!.saveGraceBudgetMs)
        assertFalse("75 minutes are over, and the new two minutes run", isLocked)
        playFor(120)
        assertTrue(isLocked)
        assertEquals(75 * 60_000L, row()!!.saveGraceBudgetMs)
    }

    @Test
    fun loweringAndRaisingTheLimitEarnsNoTimeToSave() = runBlocking {
        used(62, graceBudget = 60)
        setLimit(30)
        tick(game)
        tick(game)
        assertEquals(60 * 60_000L, row()!!.saveGraceBudgetMs)
        setLimit(60)
        tick(game)
        assertTrue(isLocked)
    }

    @Test
    fun anHourOfPlayIsSavedInAFewHundredWrites_andNothingIsLost() = runBlocking {
        UsageAccumulator.flushAfterMs = UsageAccumulator.FLUSH_AFTER_MS
        setLimit(600)
        tick(game)
        repeat(2_400) { tick(game) }
        tick("com.example.launcher")
        val journal = dao.getUsageJournal(pool, cycleKey())
        assertTrue("${journal.size} writes", journal.size <= 260)
        assertEquals(row()!!.usedMs, journal.sumOf { it.deltaMs })
        assertEquals(3_600_000.0, row()!!.usedMs.toDouble(), 5_000.0)
        assertEquals(3_600_000.0, RuleRuntimeStore.load(context, android.os.SystemClock.elapsedRealtime())[pool]!!.sessionMs.toDouble(), 5_000.0)
    }

    @Test
    fun readersSeeTheTimeThatIsNotSavedYet() = runBlocking {
        UsageAccumulator.flushAfterMs = UsageAccumulator.FLUSH_AFTER_MS
        tick(game)
        repeat(4) { tick(game) }
        assertNull(row())
        assertEquals(60 * 60_000L - 6_000L, (GuardStatusResolver.load(context).first as GuardStatus.Available).leftMs)
        assertEquals(6_000L, UsageSessionAggregator.today(dao, dao.getRule(pool)!!, nowUtc()).appSummaries.single().totalMs)
        assertEquals("the usage view saves first", 6_000L, row()!!.usedMs)
    }

    @Test
    fun screenOffSaves() = runBlocking {
        UsageAccumulator.flushAfterMs = UsageAccumulator.FLUSH_AFTER_MS
        tick(game)
        tick(game)
        GameLockoutCoordinator.saveUsage(context)
        assertEquals(1_500L, row()!!.usedMs)
    }

    private fun widgetDraws() = shadowOf(context).broadcastIntents.count { it.action == AppWidgetManager.ACTION_APPWIDGET_UPDATE }

    @Test
    fun theWidgetIsDrawnOnlyWhenItChanges_alsoForExtraTime() = runBlocking {
        shadowOf(AppWidgetManager.getInstance(context)).createWidget(GuardWidgetProvider::class.java, R.layout.guard_widget)
        setLimit(60, enabled = false)
        tick()
        val whilePaused = widgetDraws()
        repeat(5) { tick() }
        assertEquals(whilePaused, widgetDraws())

        setLimit(60)
        tick()
        val before = widgetDraws()
        tick()
        assertEquals(before, widgetDraws())
        GrantsLedger.addEarnedTime(context, dao.getRule(pool)!!, 15, nowUtc(), "test")
        tick()
        assertEquals(before + 1, widgetDraws())
    }

    @Test
    fun widgetAndTileNameTheTimeToSave() = runBlocking {
        used(61)
        assertEquals(GuardStatus.SaveGrace(60_000L), GuardStatusResolver.load(context).first)
        used(61, graceBudget = 60)
        assertTrue(GuardStatusResolver.load(context).first is GuardStatus.Exhausted)
    }

    @Test
    fun aSecondLockOnTheSameDayIsRecordedAgain() = runBlocking {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        suspend fun applied() = dao.observeLockEvents(200).first().count { it.eventType == "ENFORCEMENT_APPLIED" }
        used(70, graceBudget = 60)
        tick(game)
        tick(game)
        assertEquals(1, applied())
        setLimit(120)
        tick(game)
        assertFalse(isLocked)
        setLimit(60)
        tick(game)
        assertEquals(2, applied())
    }

    @Test
    fun anUpdateDuringTheTimeToSaveDoesNotLock() = runBlocking {
        suspend fun relocks() = ReinstallGuard.evaluateReinstall(
            dao, PackageIdentityKey(ReinstallGuard.currentUserSerial(context), game, null), nowUtc()
        ) { cycleKey() }.shouldRelock
        used(61)
        assertFalse(relocks())
        used(61, graceBudget = 60)
        assertTrue(relocks())
    }
}

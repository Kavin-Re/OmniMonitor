package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import java.time.Duration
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock

/** Time for one app only, through the real tick: what opens, what stays closed, and what ends it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class AppPassTickTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val youtube = "com.google.android.youtube"
    private val game = "com.supercell.test"
    private val chrome = "com.android.chrome"
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val starter = BlockerLauncher.starter
    private val launched = mutableListOf<Intent>()
    private var front: String? = null

    private fun now() = TrustedTimeClock.now(context = context).trustedUtcMs

    @Before
    fun setUp() = runBlocking {
        SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(60))
        BlockerLauncher.starter = { _, intent -> launched += intent }
        ShadowSettings.setCanDrawOverlays(true)
        UrlBarGamingWatcher.onServiceStarted()
        GameLaunchPromptManager.setEnabled(context, false)
        for (pkg in listOf(youtube, game, chrome)) shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = 10_100 + pkg.length }
            }
        )
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        for (id in listOf("sleep", "study")) GameLockoutCoordinator.setScheduleEnabled(context, id, false)
        dao.upsertRule(dao.getRule(pool)!!.copy(enabled = true, dailyBudgetMs = 60 * 60_000L, maxSessionMs = 0L, zoneId = "UTC"))
        for (pkg in listOf(youtube, game)) GameLockoutCoordinator.setAppPoolMembership(context, pool, pkg, true)
        SharedAppSessionManager.setSharedModeEnabled(context, true)
    }

    @After
    fun tearDown() {
        UrlBarGamingWatcher.onServiceStopped()
        BlockerLauncher.starter = starter
        ShadowSettings.setCanDrawOverlays(false)
    }

    private suspend fun used(minutes: Long, ruleId: String = pool) {
        val rule = dao.getRule(ruleId)!!
        UsageAccumulator.clear()
        dao.upsertPoolUsage(
            LockPoolUsageEntity(
                ruleId, LockPolicyEngine.computeCycleKey(now(), rule.zoneId, rule.resetHour),
                LockPolicyEngine.UNION_PACKAGE, -1, minutes * 60_000L, true, now()
            )
        )
    }

    /** Opens the app or page as Android reports it, and looks once. */
    private suspend fun opens(pkg: String, address: String? = null): Boolean {
        val usage = shadowOf(context.getSystemService(android.app.usage.UsageStatsManager::class.java))
        if (front != pkg) {
            front?.let { usage.addEvent(it, System.currentTimeMillis(), android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED) }
            usage.addEvent(pkg, System.currentTimeMillis(), android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED)
            front = pkg
        }
        if (address == null) UrlBarGamingWatcher.onAddressCleared(chrome) else UrlBarGamingWatcher.inspectUrlText(chrome, address)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_500))
        UrlBarGamingWatcher.interactiveWindowPackages = setOf(pkg)
        launched.clear()
        GameLockoutCoordinator.tickEnforcement(context)
        return launched.isEmpty()
    }

    private suspend fun give(target: String, grant: ParentGrant = ParentGrant.APP_15, ruleId: String = pool) =
        applyGrant(context, ruleId, target, grant, "test", unlock = ParentUnlock(UnlockMethod.PIN, now()))

    private fun minutesPass(minutes: Long) = ShadowSystemClock.advanceBy(Duration.ofMinutes(minutes))

    @Test
    fun onePassForYoutube_opensAppAndWebsite_andNothingElse() = runBlocking {
        used(60)
        assertFalse(opens(youtube))
        for (target in listOf(youtube, "webgame:youtube.com")) {
            assertNull(give(target))
            assertTrue("$target: app", opens(youtube))
            assertTrue("$target: website", opens(chrome, "m.youtube.com/watch?v=1"))
            assertFalse("$target: web filter", WebGameBlocking.shouldBlock("youtube.com"))
            assertFalse("$target: game", opens(game))
            assertFalse("$target: web game", opens(chrome, "poki.com/a"))
            assertTrue("$target: web game name", WebGameBlocking.shouldBlock("poki.com"))
            assertEquals(0, GrantsLedger.allowance(context, dao.getRule(pool)!!, now()).extraMinutes)
            minutesPass(16)
            assertTrue("$target: web filter after the end", WebGameBlocking.shouldBlock("youtube.com"))
            assertFalse("$target: after the end", opens(youtube))
            assertFalse(opens(chrome, "youtube.com/watch?v=1"))
        }
        assertTrue(dao.getActiveTimers().isEmpty())
        val rows = dao.getLockEventsBetween(0, Long.MAX_VALUE).filter { it.eventType == ParentAuditTracker.EXTRA_TIME }
        assertEquals(setOf("+15m (YouTube only) · PIN"), rows.map { it.detail }.toSet())
    }

    @Test
    fun passForAGame_opensOnlyThatGame() = runBlocking {
        used(60)
        assertNull(give(game))
        assertTrue(opens(game))
        assertFalse(opens(youtube))
        assertFalse(opens(chrome, "youtube.com/watch?v=1"))
    }

    @Test
    fun lockNow_endsThePassForGood() = runBlocking {
        used(60)
        give(youtube, ParentGrant.APP_30)
        assertTrue(opens(youtube))
        GrantsLedger.lockNow(context, dao.getRule(pool)!!, 10, now(), "parent")
        assertFalse(opens(youtube))
        assertTrue(WebGameBlocking.shouldBlock("youtube.com"))
        minutesPass(11)
        assertFalse(opens(youtube))
    }

    @Test
    fun aPassDoesNotEndLockNow() = runBlocking {
        used(10)
        GrantsLedger.lockNow(context, dao.getRule(pool)!!, 60, now(), "parent")
        assertNotNull(give(youtube))
        assertFalse(opens(youtube))
        assertFalse(opens(game))
        assertTrue(dao.getActiveTimers().isEmpty())
    }

    @Test
    fun aPassDoesNotEndAStudySprint_andASprintOutranksIt() = runBlocking {
        used(10)
        give(youtube, ParentGrant.APP_30)
        GameLockoutCoordinator.startStudySprint(context, 20)
        assertFalse(opens(youtube))
        assertTrue(WebGameBlocking.shouldBlock("youtube.com"))
        assertNotNull(give(youtube))
        assertFalse(opens(game))
    }

    @Test
    fun anAppWithASeparateLimit_opensWithOnePass() = runBlocking {
        val video = GameLockoutCoordinator.createCustomRule(context, "Video", 20).copy(zoneId = "UTC")
        dao.upsertRule(video)
        GameLockoutCoordinator.setAppPoolMembership(context, video.ruleId, youtube, true)
        used(60)
        used(20, video.ruleId)
        for (ruleId in listOf(pool, video.ruleId)) {
            assertFalse(opens(youtube))
            assertNull(give(youtube, ruleId = ruleId))
            assertTrue("given for $ruleId", opens(youtube))
            assertTrue(opens(chrome, "youtube.com/watch?v=1"))
            assertFalse(opens(game))
            minutesPass(16)
        }
        // A pause of either limit holds the app and ends the time given from the other one.
        assertNull(give(youtube, ParentGrant.APP_30, video.ruleId))
        GrantsLedger.lockNow(context, dao.getRule(pool)!!, 10, now(), "parent")
        assertNotNull(give(youtube, ruleId = video.ruleId))
        assertFalse(opens(youtube))
        minutesPass(11)
        assertFalse(opens(youtube))
    }

    @Test
    fun breaksAndNightQuiet_doNotEndThePass() = runBlocking {
        used(60)
        give(youtube)
        GameLockoutCoordinator.persistCooldownTimer(dao, dao.getRule(pool)!!, now(), SystemClock.elapsedRealtime())
        val night = GameLockoutCoordinator.sleepSchedule
        try {
            GameLockoutCoordinator.sleepSchedule = night.copy(enabled = true, startMinuteOfDay = 0, endMinuteOfDay = 1_439)
            assertTrue(opens(youtube))
            assertFalse(opens(game))
            minutesPass(16)
            assertFalse(opens(youtube))
        } finally {
            GameLockoutCoordinator.sleepSchedule = night
        }
    }

    @Test
    fun aClockSetBack_doesNotMakeThePassLonger() = runBlocking {
        used(60)
        give(youtube)
        SystemClock.setCurrentTimeMillis(System.currentTimeMillis() - 3 * 3_600_000L)
        assertTrue(opens(youtube))
        minutesPass(16)
        assertFalse(opens(youtube))
    }
}

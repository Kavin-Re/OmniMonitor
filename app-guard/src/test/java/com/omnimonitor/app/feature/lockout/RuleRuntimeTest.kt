package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/** Runs real ticks with apps on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RuleRuntimeTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val youtube = "com.google.android.youtube"
    private val spotify = "com.spotify.music"
    private val launched = mutableListOf<Intent>()
    private lateinit var dao: LockDao
    private val originalStarter = BlockerLauncher.starter
    private val originalFallback = BlockerLauncher.fallback

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        GameLockoutCoordinator.resetReconcilerForTest()
        GameLockoutCoordinator.drillModeEnabled = false
        SharedAppSessionManager.endAdultSession(null)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        BlockerLauncher.starter = { _, intent -> launched += intent }
        BlockerLauncher.fallback = { true }
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        dao = AppDatabase.getInstance(context).lockDao()
        addRule("a", "game.a")
        addRule("b", "game.b")
    }

    @After
    fun tearDown() {
        UrlBarGamingWatcher.interactiveWindowPackages = emptySet()
        GameLockoutCoordinator.resetReconcilerForTest()
        GameLockoutCoordinator.setMindfulPauseEnabled(context, false)
        SharedAppSessionManager.endAdultSession(null)
        PrivilegedShellExecutor.testExecutor = null
        BlockerLauncher.starter = originalStarter
        BlockerLauncher.fallback = originalFallback
        ShadowSettings.setCanDrawOverlays(false)
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private suspend fun addRule(id: String, vararg members: String, budgetMs: Long = 3_600_000L, maxSessionMs: Long = 90_000L) {
        dao.upsertRule(LockRuleEntity(id, "Rule $id", false, budgetMs, maxSessionMs, 15, 240_000L, "UTC", 4, false, true, false, 1L))
        members.forEach { GameLockoutCoordinator.setAppPoolMembership(context, id, it, true) }
    }

    private suspend fun tickWith(vararg visible: String, afterMs: Long = 0L) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        UrlBarGamingWatcher.interactiveWindowPackages = visible.toSet()
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private fun cycleKey() = LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, "UTC", 4)

    private suspend fun usedMs(ruleId: String): Long = dao.getPoolUsage(ruleId, cycleKey())?.usedMs ?: 0L

    private fun countdown() = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(4209)

    private fun setBoot(count: Int) = Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, count)

    @Test
    fun timeInOneRulesAppDoesNotCountTowardsAnotherRulesSession() = runBlocking {
        tickWith("game.a")
        tickWith("game.a", afterMs = 50_000L)
        tickWith("game.b", afterMs = 50_000L)
        assertNull(dao.getTimer("a:COOLDOWN"))
        assertNull(dao.getTimer("b:COOLDOWN"))
        tickWith("game.b", afterMs = 45_000L)
        assertNull(dao.getTimer("a:COOLDOWN"))
        assertNotNull(dao.getTimer("b:COOLDOWN"))
    }

    @Test
    fun anAppInTwoRulesCountsEachOpeningOnce() = runBlocking {
        addRule("c", "game.a")
        repeat(6) {
            open("game.a")
            open("com.example.launcher")
        }
        assertNull(dao.getTimer("a:COOLDOWN"))
        assertNull(dao.getTimer("c:COOLDOWN"))
        open("game.a")
        assertNotNull(dao.getTimer("a:COOLDOWN"))
        assertNotNull(dao.getTimer("c:COOLDOWN"))
    }

    @Test
    fun anIdleRuleKeepsTheCountdownOfTheActiveRule() = runBlocking {
        for (game in listOf("game.a", "game.b")) {
            tickWith(game)
            tickWith(game, afterMs = 1_000L)
            assertNotNull(game, countdown())
        }
        tickWith("com.example.launcher", afterMs = 1_000L)
        assertNull(countdown())
    }

    @Test
    fun aRestartResetsTheSession() = runBlocking {
        val played = mapOf("a" to RuleRuntimeState(sessionMs = 85_000L, lastActiveElapsedMs = 9_000_000L))
        setBoot(1)
        RuleRuntimeStore.save(context, played)
        assertEquals(played, RuleRuntimeStore.load(context, nowElapsedMs = 9_000_500L))
        setBoot(2)
        assertTrue(RuleRuntimeStore.load(context, nowElapsedMs = 5_000L).isEmpty())
        assertTrue(RuleRuntimeStore.load(context, nowElapsedMs = 9_500_000L).isEmpty())
        assertEquals(0L, RuleRuntimeState().gapMs(5_000L))
        tickWith("game.a")
        tickWith("game.a", afterMs = 10_000L)
        assertNull(dao.getTimer("a:COOLDOWN"))
    }

    @Test
    fun saveGraceCountdownShowsTheTimeReallyLeft() = runBlocking {
        addRule("a", budgetMs = 60_000L, maxSessionMs = 0L)
        dao.upsertPoolUsage(LockPoolUsageEntity("a", cycleKey(), LockPolicyEngine.UNION_PACKAGE, -1, 80_000L, false, 1L))
        tickWith("game.a")
        tickWith("game.a", afterMs = 10_000L)
        // `when` is based on the computer's own clock, which moves on during the test.
        assertEquals(90_000.0, (countdown().`when` - System.currentTimeMillis()).toDouble(), 3_000.0)
    }

    @Test
    fun countOnlyYoutubeStaysUncountedWhenSpotifyOpensTheChooser() = runBlocking {
        addRule("a", youtube, spotify)
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        GameLockoutCoordinator.setCountOnlyYoutubeEnabled(context, true)
        tickWith(youtube, spotify)
        tickWith(youtube, spotify, afterMs = 5_000L)
        assertEquals(spotify, launched.last().getStringExtra(LockedAppActivity.EXTRA_PACKAGE_NAME))
        assertTrue(launched.last().getBooleanExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, false))
        assertEquals(0L, usedMs("a"))
        tickWith("game.a", afterMs = 5_000L)
        assertEquals(5_000L, usedMs("a"))
    }

    @Test
    fun sharedPhoneModeSurvivesTheEndOfAnAdultSession() {
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        setBoot(1)
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.MIN_15)
        val start = android.os.SystemClock.elapsedRealtime()
        assertNull(SharedAppSessionManager.getActiveAdultSession(context, start + 16 * 60_000L))
        assertTrue(SharedAppSessionManager.isSharedModeActive(context))

        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.MIN_15)
        SharedAppSessionManager.endAdultSession(null) // Forgets the session in memory only, like a new process.
        setBoot(2)
        assertNull(SharedAppSessionManager.getActiveAdultSession(context))
        assertTrue(SharedAppSessionManager.isSharedModeActive(context))
    }

    private var nextEventMs = System.currentTimeMillis() - 1_000L

    private suspend fun open(pkg: String) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        shadowOf(context.getSystemService(UsageStatsManager::class.java))
            .addEvent(pkg, nextEventMs, Event.ACTIVITY_RESUMED)
        nextEventMs += 10
        GameLockoutCoordinator.tickEnforcement(context)
    }

    @Test
    fun mindfulPauseIsShownOncePerOpening() = runBlocking {
        GameLockoutCoordinator.setMindfulPauseEnabled(context, true)
        open("com.example.launcher")
        assertTrue(launched.isEmpty())
        open("game.a")
        assertEquals(1, launched.size)
        assertEquals("game.a", launched[0].getStringExtra(LockedAppActivity.EXTRA_PACKAGE_NAME))
        assertTrue(launched[0].getBooleanExtra(LockedAppActivity.EXTRA_MINDFUL_PAUSE, false))
        open(context.packageName)
        open("game.a")
        assertEquals(1, launched.size)
        open("com.example.launcher")
        open("game.a")
        assertEquals(2, launched.size)
    }

    @Test
    fun noMindfulPauseWhenTheSwitchIsOff() = runBlocking {
        open("game.a")
        assertTrue(launched.isEmpty())
    }
}

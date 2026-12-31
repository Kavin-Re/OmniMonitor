package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.omniguard.app.GuardSyncWorker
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

/** What a child is told before time ends, and that OmniGuard's own screens never count as opening a game. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TimeCueAndBurstTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val game = "com.example.racer"
    private val home = "com.example.launcher"
    private val launched = mutableListOf<Intent>()
    private val originalStarter = BlockerLauncher.starter
    private val originalFallback = BlockerLauncher.fallback
    private val nm get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var dao: LockDao
    private var inFront: String? = null

    @Before
    fun setUp() {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        // No privileged shell: the lock screen is the lock, as on the Moto G34 without Device Owner.
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 1 to "" }
        BlockerLauncher.starter = { _, intent -> launched += intent }
        BlockerLauncher.fallback = { true }
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        dao = AppDatabase.getInstance(context).lockDao()
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        BlockerLauncher.fallback = originalFallback
        ShadowSettings.setCanDrawOverlays(false)
    }

    private suspend fun rule(budgetMin: Long, sessionMin: Long, vararg apps: String = arrayOf(game)) {
        dao.upsertRule(LockRuleEntity(pool, "Games", false, budgetMin * 60_000L, sessionMin * 60_000L, 15, 240_000L, "UTC", 4, false, true, false, 1L))
        apps.forEach { GameLockoutCoordinator.setAppPoolMembership(context, pool, it, true) }
    }

    private suspend fun open(pkg: String, afterMs: Long = 2_000L) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        val events = shadowOf(context.getSystemService(UsageStatsManager::class.java))
        inFront?.let { events.addEvent(it, System.currentTimeMillis() - 2L, Event.ACTIVITY_PAUSED) }
        events.addEvent(pkg, System.currentTimeMillis() - 1L, Event.ACTIVITY_RESUMED)
        inFront = pkg
        GameLockoutCoordinator.tickEnforcement(context)
    }

    /** Plays on in steps of at most 30 seconds and returns every reminder title that appeared. */
    private suspend fun play(minutes: Double): List<String> {
        val titles = mutableListOf<String>()
        repeat((minutes * 2).toInt()) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
            GameLockoutCoordinator.tickEnforcement(context)
            cueTitle()?.let { if (it !in titles) titles += it }
        }
        return titles
    }

    private fun cue(): Notification? = shadowOf(nm).getNotification(4200)
    private fun cueTitle() = cue()?.extras?.getString(Notification.EXTRA_TITLE)
    private suspend fun cooldown() = dao.getActiveTimers().firstOrNull { it.timerType == "COOLDOWN" }

    @Test
    fun everySessionOfADayIsAnnounced() = runBlocking {
        rule(budgetMin = 240, sessionMin = 12)
        open(game)
        val first = play(12.0)
        assertEquals(listOf("10 minutes until a break", "5 minutes until a break", "1 minute until a break"), first)
        assertNotNull(cooldown())
        assertNull("the reminder goes with the time it announced", cue())
        open(home)
        open(game, afterMs = 16 * 60_000L)
        assertNull(cooldown())
        assertEquals(first, play(12.0))
    }

    @Test
    fun theReminderNamesTheTimeThatIsReallyLeft() = runBlocking {
        rule(budgetMin = 60, sessionMin = 0)
        val key = LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, "UTC", 4)
        dao.upsertPoolUsage(LockPoolUsageEntity(pool, key, "*", -1, 57 * 60_000L, false, 0L))
        open(game)
        assertEquals("3 minutes left today", cueTitle())
        assertEquals("drops down over a full screen game", NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(cue()!!.channelId).importance)
        assertNull("but silently", nm.getNotificationChannel(cue()!!.channelId).sound)
    }

    @Test
    fun withSixMinutesLeft_nobodyHearsAboutTen() {
        val rule = LockRuleEntity("r", "r", true, 60 * 60_000L, 0L, 15, 90_000L, "UTC", 4, false, true, false, 0L)
        fun cueWith(leftMs: Long) = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule, LockPoolUsageEntity("r", "c", "*", -1, 60 * 60_000L - leftMs, false, 0L), setOf("g"), setOf("g"), true, false,
                NotificationManager.INTERRUPTION_FILTER_ALL, 0L, 0L, false, 0L
            )
        ).warningMinutesLeft
        assertNull(cueWith(6 * 60_000L))
        assertEquals(10, cueWith(9 * 60_000L))
        assertEquals(5, cueWith(5 * 60_000L))
    }

    @Test
    fun aReminderDuringDoNotDisturbIsLeftToAndroid_notDropped() = runBlocking {
        rule(budgetMin = 4, sessionMin = 0)
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        open(game)
        assertEquals("4 minutes left today", cueTitle())
        assertTrue(dao.getLockEventsBetween(0L, Long.MAX_VALUE).any { it.eventType == "WARNING_SUPPRESSED" })
    }

    @Test
    fun extraTimeIsAnnouncedBeforeItEnds_onlyWhenTheAppClosesWithIt() = runBlocking {
        rule(budgetMin = 0, sessionMin = 0)
        GrantsLedger.startPass(
            context, TimedPassAndFriction.createTimedPass(pool, 15, TrustedTimeClock.now(context = context).trustedUtcMs, "test")
        )
        open(game)
        assertNull(cueTitle())
        assertEquals(listOf("5 minutes of extra time left", "1 minute of extra time left"), play(14.5))
        assertTrue(launched.isEmpty())
    }

    @Test
    fun theLiveTimerShowsTheBreakWhenItComesFirst() = runBlocking {
        rule(budgetMin = 60, sessionMin = 30)
        open(game)
        play(2.0)
        val timer = shadowOf(nm).getNotification(4209)
        assertEquals("Until your next break", timer.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(timer.`when` - System.currentTimeMillis() < 29 * 60_000L)
    }

    @Test
    fun ourOwnDialogsAreNotOpenings_realOnesStillAre() = runBlocking {
        rule(budgetMin = 240, sessionMin = 0)
        repeat(6) {
            open(home)
            open(game)
            open(context.packageName)
            open(game)
        }
        assertNull("six openings with a dialog each are six, not twelve", cooldown())
        open(home)
        open(game)
        assertNotNull(cooldown())
    }

    @Test
    fun tryingAgainDuringABreakDoesNotMakeItLonger() = runBlocking {
        rule(budgetMin = 240, sessionMin = 0)
        repeat(7) { open(home); open(game) }
        val end = cooldown()!!.expiresAtUtc
        repeat(4) { open(home, afterMs = 20_000L); open(game) }
        assertEquals(end, cooldown()!!.expiresAtUtc)
    }

    @Test
    fun aParentWhoSwitchesOftenIsNotSentOnABreak() = runBlocking {
        val youtube = "com.google.android.youtube"
        rule(budgetMin = 60, sessionMin = 0, youtube)
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.UNTIL_LOCK)
        repeat(10) { open(home); open(youtube) }
        assertNull(cooldown())
        assertTrue(launched.isEmpty())
    }

    @Test
    fun duringABreakYoutubeShowsTheLockScreen_notAChoiceThatIsNotThere() = runBlocking {
        val youtube = "com.google.android.youtube"
        rule(budgetMin = 60, sessionMin = 30, youtube)
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        GameLockoutCoordinator.persistCooldownTimer(
            dao, dao.getRule(pool)!!, TrustedTimeClock.now(context = context).trustedUtcMs, android.os.SystemClock.elapsedRealtime()
        )
        open(youtube)
        assertTrue(launched.isNotEmpty())
        assertFalse(launched.any { it.getBooleanExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, false) })
    }

    @Test
    @Config(sdk = [31]) // From Android 13 on Robolectric always has a network clock.
    fun aClockSetTwoMonthsAhead_deletesNothing() = runBlocking {
        rule(budgetMin = 60, sessionMin = 0)
        // The saved time says that the wall clock is 60 days ahead.
        val now = System.currentTimeMillis() - 60L * 86_400_000L
        context.getSharedPreferences("omni_trusted_time_anchor", 0).edit().putLong("anchor_utc", now)
            .putLong("anchor_elapsed", android.os.SystemClock.elapsedRealtime())
            .putString("anchor_boot", "boot_${SharedAppSessionManager.safeBootCount(context)}").commit()
        GrantsLedger.lockNow(context, dao.getRule(pool)!!, 0, now, "parent")
        val worker = TestListenableWorkerBuilder<GuardSyncWorker>(context).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue(AppDatabase.getInstance(context).grantDao().getLive(pool, now).any { it.type == GrantsLedger.TYPE_LOCK_NOW })
    }
}

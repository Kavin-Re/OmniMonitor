package com.omnimonitor.app.feature.lockout

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.usage.UsageTransition
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowUsageStatsManager

/** Time that Android knows about must count, also when OmniGuard or its helpers were not running. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LostTimeTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val game = "game.a"
    private val youtube = "com.google.android.youtube"
    private val chrome = "com.android.chrome"
    private val host = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity"
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val originalStarter = BlockerLauncher.starter

    /** 2027-01-15, 08:00 UTC. In a test class System.currentTimeMillis() is the real clock. */
    private val start = 1_800_000_000_000L
    private var nowMs = start
    private val minute = 60_000L

    @Before
    fun setUp() = runBlocking {
        SystemClock.setCurrentTimeMillis(start)
        WallClock.source = { nowMs }
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        BlockerLauncher.starter = { _, _ -> }
        GameLaunchPromptManager.setEnabled(context, false)
        UsageAccumulator.flushAfterMs = UsageAccumulator.FLUSH_AFTER_MS
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        setLimit(20 * 60)
        GameLockoutCoordinator.setAppPoolMembership(context, pool, game, true)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
    }

    private suspend fun setLimit(minutes: Int, maxSessionMinutes: Int = 0) = dao.upsertRule(
        dao.getRule(pool)!!.copy(
            enabled = true, dailyBudgetMs = minutes * minute, maxSessionMs = maxSessionMinutes * minute, cooldownMinutes = 10,
            zoneId = "UTC", updatedAtUtc = 1L
        )
    )

    private fun event(pkg: String, type: Int, atMs: Long = nowMs, page: String = "Main") =
        shadowOf(context.getSystemService(UsageStatsManager::class.java)).addEvent(
            ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass(page).setTimeStamp(atMs).setEventType(type).build()
        )

    private fun open(pkg: String, atMs: Long = nowMs) = event(pkg, Event.ACTIVITY_RESUMED, atMs)

    private fun leave(pkg: String, atMs: Long = nowMs) {
        event(pkg, Event.ACTIVITY_PAUSED, atMs)
        event("com.example.launcher", Event.ACTIVITY_RESUMED, atMs)
        event(pkg, Event.ACTIVITY_STOPPED, atMs + 500)
    }

    private suspend fun tick(afterMs: Long = 1_500L) {
        nowMs += afterMs
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private suspend fun tickFor(ms: Long) = repeat((ms / 1_500).toInt()) { tick() }

    private suspend fun processDies() {
        UsageAccumulator.clear()
        GameLockoutCoordinator.resetReconcilerForTest()
        UrlBarGamingWatcher.onServiceStopped()
    }

    private fun day(atMs: Long = nowMs) = LockPolicyEngine.computeCycleKey(atMs, "UTC", 4)
    private suspend fun usedMs(atMs: Long = nowMs): Long {
        UsageAccumulator.flush(dao)
        return dao.getPoolUsage(pool, day(atMs))?.usedMs ?: 0L
    }
    private fun assertMinutes(expected: Double, ms: Long) = assertEquals(expected, ms / 60_000.0, 0.06)

    // ---- time without OmniGuard ----

    @Test
    fun aGameThatStaysOpenWhileOmniGuardIsGone_countsInFull() = runBlocking {
        tick(); open(game)
        tickFor(10 * minute)
        processDies()
        tick(20 * minute)
        tickFor(5 * minute)
        assertMinutes(35.0, usedMs())
        assertEquals("the usage view shows the same", usedMs(), dao.getUsageJournal(pool, day()).sumOf { it.deltaMs })
    }

    @Test
    fun aGameOpenedAndClosedWhileOmniGuardWasGone_counts() = runBlocking {
        tick()
        UsageAccumulator.flush(dao)
        processDies()
        open(game, nowMs + 5 * minute)
        leave(game, nowMs + 25 * minute)
        tick(40 * minute)
        assertMinutes(20.0, usedMs())
    }

    @Test
    fun whenOnlyTheWorkerTicks_allTimeCounts_inTheSameAndInNewProcesses() = runBlocking {
        tick(); open(game)
        repeat(4) { tick(15 * minute) }
        assertMinutes(60.0, usedMs())
        repeat(4) { processDies(); tick(15 * minute) }
        assertMinutes(120.0, usedMs())
    }

    @Test
    fun nothingCountsTwice_whenTheProcessDiesBetweenTwoSaves() = runBlocking {
        tick(); open(game)
        tickFor(613_500)
        processDies()
        tick(1_500)
        tickFor(60_000)
        assertEquals(675_000.0, usedMs().toDouble(), 1_500.0)
    }

    @Test
    fun theTimeIsSplitAtTheDailyReset() = runBlocking {
        val reset = LockPolicyEngine.nextResetUtcMs(start, "UTC", 4)
        tick(reset - start - 30 * minute); open(game)
        tick()
        processDies()
        tick(60 * minute)
        assertMinutes(30.0, usedMs(reset - 1))
        assertMinutes(30.0, usedMs(reset + 1))
    }

    @Test
    fun theLimitHoldsAtOnce_andTheBreakIsNotPutOff() = runBlocking {
        setLimit(30)
        tick(); open(game)
        tickFor(minute)
        processDies()
        tick(40 * minute)
        assertTrue(game in GameLockoutCoordinator.currentlyLockedPackages)
        setLimit(600, maxSessionMinutes = 30)
        GameLockoutCoordinator.tickEnforcement(context)
        tick()
        assertTrue("41 minutes in a row", dao.getActiveTimers().any { it.timerType == "COOLDOWN" })
    }

    @Test
    fun aRestartOfThePhone_doesNotForgetWhatWasOpen() = runBlocking {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 5)
        tick(); open(game)
        tick()
        processDies()
        event("android", Event.DEVICE_SHUTDOWN, nowMs + 10 * minute)
        event("android", Event.DEVICE_STARTUP, nowMs + 12 * minute)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 6)
        tick(15 * minute)
        assertMinutes(10.0, usedMs())
    }

    @Test
    fun passesPausesAndNightQuietStayOut() = runBlocking {
        tick(); open(game)
        dao.upsertTimer(TimedPassAndFriction.createTimedPass(pool, 15, nowMs, "test"))
        processDies()
        tick(25 * minute)
        assertMinutes(10.0, usedMs())

        dao.upsertTimer(TimedPassAndFriction.createAppScopedPass(pool, game, 15, nowMs, "test"))
        processDies()
        tick(25 * minute)
        assertMinutes(20.0, usedMs())

        GrantsLedger.lockNow(context, dao.getRule(pool)!!, 15, nowMs, "test")
        processDies()
        tick(25 * minute)
        assertMinutes(30.0, usedMs())

        val minuteOfDay = ((nowMs / minute) % 1_440).toInt()
        GameLockoutCoordinator.setSleepWindow(context, minuteOfDay, minuteOfDay + 10)
        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", true)
        processDies()
        tick(25 * minute)
        assertEquals(45.0, usedMs() / 60_000.0, 1.1)
    }

    @Test
    fun aParentsTimeStaysOut() = runBlocking {
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        GameLockoutCoordinator.setAppPoolMembership(context, pool, youtube, true)
        open(youtube)
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.UNTIL_CLOSE)
        tick()
        processDies()
        tick(20 * minute)
        assertEquals(0L, usedMs())
    }

    @Test
    fun withoutAnAnswerFromAndroid_theGapIsCountedLater() = runBlocking {
        tick(); tick()
        val openedAt = nowMs
        processDies()
        usageAccess(false)
        tick(20 * minute)
        assertEquals(0L, usedMs())
        usageAccess(true)
        open(game, openedAt)
        tick(20_000); tick()
        // The game is seen again only now, so the seconds since the last try count like a new opening.
        assertMinutes(20.05, usedMs())
    }

    private fun usageAccess(on: Boolean) = shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
        AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName,
        if (on) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED
    )

    @Test
    fun theFirstStartAddsNothing() = runBlocking {
        open(game, start - 30 * minute)
        tick(); tick()
        assertEquals(1_500L, usedMs())
    }

    // ---- no answer from Android ----

    @Test
    fun anAppOpenedWhileAndroidDidNotAnswer_isFoundAfterwards() {
        val cursor = ForegroundEventCursor()
        val events = listOf(
            UsageTransition("home", "Main", Event.ACTIVITY_RESUMED, 1_000), UsageTransition("home", "Main", Event.ACTIVITY_PAUSED, 100_000),
            UsageTransition(game, "Main", Event.ACTIVITY_RESUMED, 100_001)
        ).map { it.copy(timestampMs = start + it.timestampMs) }
        fun visible(second: Long): Set<String> {
            val now = start + second * 1_000
            return cursor.update(now, now, second * 1_000 + 1_000_000) { from, to ->
                if (second in 90..110) null else events.filter { it.timestampMs in from until minOf(to, now) }
            }.visible
        }
        assertEquals(setOf("home"), visible(89))
        assertEquals("the last state stays", setOf("home"), (90L..110L).map(::visible).last())
        for (second in 111L..1_800L) assertEquals("at $second s", setOf(game), visible(second))
    }

    // ---- web apps ----

    private val webGame = "org.chromium.webapk.game"
    private val webNews = "org.chromium.webapk.news"
    private fun transition(ms: Long, pkg: String, type: Int, page: String = "Main") = UsageTransition(pkg, page, type, start + ms)

    private val twoWebApps = listOf(
        transition(1_000, webGame, Event.ACTIVITY_RESUMED), transition(1_400, webGame, Event.ACTIVITY_PAUSED),
        transition(1_500, chrome, Event.ACTIVITY_RESUMED, host), transition(59_900, chrome, Event.ACTIVITY_PAUSED, host),
        transition(59_950, "home", Event.ACTIVITY_RESUMED), transition(60_200, chrome, Event.ACTIVITY_STOPPED, host),
        transition(61_050, webNews, Event.ACTIVITY_RESUMED), transition(61_400, webNews, Event.ACTIVITY_PAUSED),
        transition(61_500, chrome, Event.ACTIVITY_RESUMED, host)
    )

    private fun owners(hosts: WebAppHosts, events: List<UsageTransition>, guess: (List<String>, Long) -> String?) =
        hosts.attribute(events, guess).filter { it.className == host }.map { it.packageName }

    @Test
    fun aWebAppFromTheRecentApps_isTheLimitedOne_orTheOneInTheTitle() {
        val fromRecents = twoWebApps + listOf(
            transition(119_900, chrome, Event.ACTIVITY_PAUSED, host), transition(119_950, "home", Event.ACTIVITY_RESUMED),
            transition(120_000, chrome, Event.ACTIVITY_RESUMED, host), transition(120_500, chrome, Event.ACTIVITY_STOPPED, host)
        )
        val labels = mapOf(webGame to "Game", webNews to "News")
        fun guess(vararg titles: String): (List<String>, Long) -> String? =
            { before, _ -> WebAppHosts.guess(before, setOf(webGame), titles.toList()) { labels.getValue(it) } }
        val expected = listOf(webGame, webGame, webGame, webNews, webNews, webGame, webNews)
        val hosts = WebAppHosts()
        assertEquals(expected, owners(hosts, fromRecents, guess()))
        assertEquals("read again", expected, owners(hosts, fromRecents, guess("News")))
        assertEquals(webNews, owners(WebAppHosts(), fromRecents, guess("News"))[5])
    }

    @Test
    fun aWebAppIsStillTheSame_afterTheScreenWasOff() {
        val events = twoWebApps + listOf(
            transition(90_000, "android", Event.SCREEN_NON_INTERACTIVE), transition(90_100, chrome, Event.ACTIVITY_PAUSED, host),
            transition(90_200, chrome, Event.ACTIVITY_STOPPED, host), transition(200_000, chrome, Event.ACTIVITY_RESUMED, host)
        )
        assertEquals(webNews, owners(WebAppHosts(), events) { _, _ -> webGame }.last())
    }

    @Test
    fun aWebAppStartedLongAgo_isKnownAfterARestart() {
        val prefs = context.getSharedPreferences(WebAppHosts.PREFS, 0)
        WebAppHosts(prefs).attribute(twoWebApps.take(3))
        val later = listOf(transition(27 * 60 * minute, chrome, Event.ACTIVITY_RESUMED, host))
        assertEquals(listOf(webGame), owners(WebAppHosts(prefs), later) { before, _ -> before.firstOrNull() })
    }

    // ---- websites ----

    private fun serviceRuns() {
        UrlBarGamingWatcher.onServiceStarted()
    }

    @Test
    fun aGameWebsiteInFullScreen_countsAfterARestart() = runBlocking {
        open(chrome); serviceRuns()
        UrlBarGamingWatcher.inspectUrlText(chrome, "poki.com/en/g/x")
        tickFor(minute)
        val before = usedMs()
        assertTrue(before > 50_000)
        processDies(); serviceRuns()
        tick()
        tickFor(10 * minute)
        assertMinutes(10.0, usedMs() - before)
    }

    @Test
    fun aWebsiteIsNotRemembered_whenTheBrowserWasLeft_orShowsAnotherAddress() = runBlocking {
        open(chrome); serviceRuns()
        UrlBarGamingWatcher.inspectUrlText(chrome, "poki.com/en/g/x")
        tick()
        processDies()
        leave(chrome, nowMs + 1_000); open(chrome, nowMs + 10_000)
        serviceRuns()
        tick(20_000)
        assertNull(UrlBarGamingWatcher.lastMatch.value)

        UrlBarGamingWatcher.inspectUrlText(chrome, "poki.com/en/g/x")
        tick()
        processDies(); serviceRuns()
        UrlBarGamingWatcher.inspectUrlText(chrome, "news.example.com")
        tick()
        assertNull(UrlBarGamingWatcher.lastMatch.value)
    }

    @Test
    fun withoutTheService_aRememberedWebsiteDoesNotStayOpen() = runBlocking {
        open(chrome); serviceRuns()
        UrlBarGamingWatcher.inspectUrlText(chrome, "poki.com/en/g/x")
        tick()
        processDies()
        tick(40_000); tick()
        assertNull(UrlBarGamingWatcher.lastMatch.value)
    }
}

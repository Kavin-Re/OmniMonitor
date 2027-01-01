package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.usage.UsageTransition
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock

/** Apps that are installed after the setup: they get the daily limit by themselves, and no way of opening them is free. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NewAppEnrollerTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val game = "com.example.newracer"
    private val webApp = "org.chromium.webapk.a1b2c3_v2"
    private val commands = mutableListOf<String>()
    private val launched = mutableListOf<Intent>()
    private val originalStarter = BlockerLauncher.starter
    private lateinit var dao: LockDao

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L) // A Friday.
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { commands += it; 0 to "" }
        BlockerLauncher.starter = { _, intent -> launched += intent }
        ShadowSettings.setCanDrawOverlays(true)
        dao = AppDatabase.getInstance(context).lockDao()
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 60 * 60_000L))
        for (id in listOf("sleep", "study")) GameLockoutCoordinator.setScheduleEnabled(context, id, false)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun install(name: String, category: Int = ApplicationInfo.CATEGORY_UNDEFINED) =
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply { packageName = name; uid = 10_200; this.category = category }
            }
        )

    private suspend fun installed(name: String, category: Int = ApplicationInfo.CATEGORY_UNDEFINED) {
        install(name, category)
        PackageChangeReceiver().onPackageChanged(context, name)
    }

    private suspend fun limited() = dao.getMembersForRule(pool).filter { !it.excluded }.map { it.packageName }.toSet()
    private suspend fun setMinutes(minutes: Int) = dao.upsertRule(dao.getRule(pool)!!.copy(dailyBudgetMs = minutes * 60_000L))
    private fun suspended(name: String) = commands.any { it.contains("suspend --user 0 $name") && !it.contains("unsuspend") }

    private suspend fun event(pkg: String, cls: String, type: Int) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        shadowOf(context.getSystemService(UsageStatsManager::class.java)).addEvent(
            org.robolectric.shadows.ShadowUsageStatsManager.EventBuilder.buildEvent()
                .setPackage(pkg).setClass(cls).setEventType(type).setTimeStamp(System.currentTimeMillis() - 1L).build()
        )
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private fun lockScreens() = launched.filter { it.getStringExtra(LockedAppActivity.EXTRA_REASON) == "This app is taking a break." }
        .map { it.getStringExtra(LockedAppActivity.EXTRA_PACKAGE_NAME) }

    @Test
    fun aNewGame_isLimitedAtOnce_andStaysOpenWhileTimeIsLeft() = runBlocking {
        installed(game, ApplicationInfo.CATEGORY_GAME)
        assertTrue(game in limited())
        assertEquals("AUTO_CATEGORY_GAME", dao.getMembersByPackage(game, 0).single().source)
        assertFalse(suspended(game))
        assertFalse(game in GameLockoutCoordinator.currentlyLockedPackages)
    }

    @Test
    fun theBroadcastItself_addsTheGame() = runBlocking {
        install(game, ApplicationInfo.CATEGORY_GAME)
        PackageChangeReceiver().onReceive(
            context, Intent(Intent.ACTION_PACKAGE_ADDED, android.net.Uri.parse("package:$game"))
        )
        val deadline = System.nanoTime() + 5_000_000_000L
        while (game !in limited() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(game in limited())
    }

    @Test
    fun withoutTimeToday_aNewAppIsLockedAtOnce() = runBlocking {
        setMinutes(0)
        for ((name, category) in listOf(
            game to ApplicationInfo.CATEGORY_GAME, webApp to -1, "org.schabi.newpipe" to ApplicationInfo.CATEGORY_VIDEO
        )) {
            installed(name, category)
            assertTrue("$name not suspended", suspended(name))
            assertTrue("$name not locked", name in GameLockoutCoordinator.currentlyLockedPackages)
        }
    }

    @Test
    fun weekendsOnly_locksANewGameOnAWeekday() = runBlocking {
        dao.upsertRule(dao.getRule(pool)!!.copy(zoneId = "UTC", weekendOnly = true))
        installed(game, ApplicationInfo.CATEGORY_GAME)
        assertTrue(suspended(game))
    }

    @Test
    fun nightQuiet_locksANewGame_alsoRightAfterARestart() = runBlocking {
        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", true)
        GameLockoutCoordinator.setSleepWindow(context, 0, 1439)
        // A new process knows no schedule until somebody reads it.
        GameLockoutCoordinator.sleepSchedule = GameLockoutCoordinator.sleepSchedule.copy(enabled = false)
        install(game, ApplicationInfo.CATEGORY_GAME)
        GameLockoutCoordinator.reconcileChangedPackages(context)
        assertTrue(game in limited())
        assertTrue(suspended(game))
    }

    @Test
    fun practiceMode_neverSuspendsANewGame() = runBlocking {
        setMinutes(0)
        GameLockoutCoordinator.drillModeEnabled = true
        installed(game, ApplicationInfo.CATEGORY_GAME)
        assertTrue(game in limited())
        assertFalse(suspended(game))
    }

    @Test
    fun whatTheOwnerExcluded_staysExcluded_onEveryWay() = runBlocking {
        setMinutes(0)
        for (name in listOf(game, webApp, "com.github.libretube")) {
            dao.upsertMember(LockRuleMemberEntity(pool, name, 0, null, "MANUAL_EXCLUDE", true))
            installed(name, ApplicationInfo.CATEGORY_GAME)
            event(name, "$name.Main", Event.ACTIVITY_RESUMED)
        }
        GameLockoutCoordinator.reconcileChangedPackages(context)
        assertEquals(emptySet<String>(), limited())
        assertTrue(launched.isEmpty())
    }

    @Test
    fun otherApps_protectedApps_andBrowsers_areLeftAlone() = runBlocking {
        val browser = "com.example.gamingbrowser"
        val component = ComponentName(browser, "$browser.Main")
        install(browser, ApplicationInfo.CATEGORY_GAME)
        shadowOf(context.packageManager).apply {
            addActivityIfNotPresent(component)
            addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE); addCategory(Intent.CATEGORY_DEFAULT); addDataScheme("http")
            })
        }
        PackageChangeReceiver().onPackageChanged(context, browser)
        assertTrue(UrlBarGamingWatcher.isBrowser(browser))
        for (name in listOf(
            "com.example.notes", "com.example.mybank", "com.android.chrome", "com.beemdevelopment.aegis",
            "com.google.android.youtube", "com.google.android.apps.youtube.music", "app.revanced.manager"
        )) installed(name)
        assertEquals(emptySet<String>(), limited())
    }

    @Test
    fun otherYoutubeApps_andWebApps_areKnownByName() {
        for (name in listOf(
            "org.schabi.newpipe", "net.newpipe.app", "InfinityLoop1309.NewPipeEnhanced", "com.github.libretube",
            "com.futo.platformplayer", "org.polymorphicshade.tubular", "free.rm.skytube.oss", "app.revanced.android.youtube"
        )) assertEquals(name, GameClassification.AUTO_YOUTUBE_CLIENT, GameClassifier.classify(GameCandidateInfo(name, -1)))
        assertEquals(GameClassification.AUTO_WEB_APP, GameClassifier.classify(GameCandidateInfo(webApp, -1)))
    }

    @Test
    fun anInstallWhileTheGuardWasOff_isFound_withoutAndroidsListOfChanges() = runBlocking {
        for (name in listOf(webApp, "org.schabi.newpipe")) install(name)
        install(game, ApplicationInfo.CATEGORY_GAME)
        // The list begins again with each restart and says nothing here.
        GameLockoutCoordinator.reconcileChangedPackages(context)
        assertEquals(setOf(game, webApp, "org.schabi.newpipe"), limited())
    }

    @Test
    fun aGameNobodyAnnounced_isLimitedWhenItOpens() = runBlocking {
        setMinutes(0)
        install(game, ApplicationInfo.CATEGORY_GAME)
        PrivilegedShellExecutor.testExecutor = null
        // From a notification or a pinned shortcut: no launcher before it, and not its main screen.
        event(game, "$game.DeepLinkActivity", Event.ACTIVITY_RESUMED)
        assertEquals(listOf(game), lockScreens())
    }

    @Test
    fun aWebApp_isCountedAndLocked_whileItsPageRunsInsideChrome() = runBlocking {
        val host = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity"
        PrivilegedShellExecutor.testExecutor = null
        installed(webApp)
        event(webApp, "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity", Event.ACTIVITY_RESUMED)
        event("com.android.chrome", host, Event.ACTIVITY_RESUMED)
        event(webApp, "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity", Event.ACTIVITY_PAUSED)
        repeat(5) { ShadowSystemClock.advanceBy(Duration.ofSeconds(3)); GameLockoutCoordinator.tickEnforcement(context) }
        val rule = dao.getRule(pool)!!
        val key = LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, rule.zoneId, rule.resetHour)
        assertTrue((dao.getPoolUsage(pool, key)?.usedMs ?: 0L) >= 15_000L)
        setMinutes(0)
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(webApp, lockScreens().last())
    }

    @Test
    fun aNormalChromeTab_afterAWebApp_isNotTheWebApp() {
        fun at(pkg: String, cls: String, type: Int, ms: Long) = UsageTransition(pkg, cls, type, ms)
        val host = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity"
        val events = listOf(
            at("com.android.chrome", host, Event.ACTIVITY_RESUMED, 1),
            at(webApp, "Main", Event.ACTIVITY_RESUMED, 10), at("com.android.chrome", host, Event.ACTIVITY_RESUMED, 11),
            at("com.android.chrome", host, Event.ACTIVITY_PAUSED, 20),
            at("com.android.chrome", "org.chromium.chrome.browser.ChromeTabbedActivity", Event.ACTIVITY_RESUMED, 21)
        )
        val hosts = WebAppHosts()
        val expected = listOf("com.android.chrome", webApp, webApp, webApp, "com.android.chrome")
        assertEquals(expected, hosts.attribute(events).map { it.packageName })
        assertEquals("read again", expected, hosts.attribute(events).map { it.packageName })
    }

    @Test
    fun tryNow_isLimitedLikeAGame() = runBlocking {
        setMinutes(0)
        event("android.instant_app", "android.instant_class", Event.ACTIVITY_RESUMED)
        assertEquals(listOf("android.instant_app"), lockScreens())
        assertFalse("there is nothing to suspend", suspended("android.instant_app"))
    }

    @Test
    fun beforeTheSetup_nothingIsAdded() = runBlocking {
        dao.deleteRule(pool)
        install(game, ApplicationInfo.CATEGORY_GAME)
        assertEquals(emptySet<String>(), NewAppEnroller.enroll(context))
    }
}

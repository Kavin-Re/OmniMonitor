package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.notifications.NotificationAccess
import android.app.Application
import android.app.NotificationManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardMainActivity
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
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

/** When and where the time was spent: the journal, the seven days, the view and the evening summary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageTimeTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val utc = ZoneId.of("UTC")
    private val minute = 60_000L
    private val rule = LockRuleEntity(
        GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, "All Games Pool", true, 60 * minute, 0L, 0, 240_000L, "UTC", 4, false, true, false, 1L
    )
    private val today = LocalDate.of(2027, 1, 15)
    private val web = "TICK|Chrome|m.youtube.com"

    @Before
    fun setUp() = runBlocking { dao.upsertRule(rule) }

    private fun at(date: LocalDate, hour: Int, min: Int = 0) = date.atTime(hour, min).atZone(utc).toInstant().toEpochMilli()

    private suspend fun use(pkg: String, endUtc: Long, ms: Long, source: String = "TICK", r: LockRuleEntity = rule) {
        val key = LockPolicyEngine.computeCycleKey(endUtc, r.zoneId, r.resetHour)
        dao.insertUsageJournal(LockUsageJournalEntity(0, r.ruleId, key, pkg, 0, "runtime", 0L, ms, ms, source, endUtc))
    }

    // --- Where ---

    @Test
    fun whereLabelsSurviveOddNamesAndOldRows() {
        fun where(browser: String?, domain: String?, pip: Boolean = false) =
            UsageSessionAggregator.formatWhereLabel(UsageSessionAggregator.encodeSource("TICK", browser, domain, pip))
        assertEquals("Chrome • m.youtube.com", where("Chrome", "m.youtube.com"))
        assertEquals("Chrome • m.youtube.com", where("Chrome", "https://user@M.YouTube.com:443/watch?v=a|b#c"))
        assertEquals("My Browser • poki.com", where("My|Browser\n", "poki.com. Not secure"))
        assertEquals("App", where("Chrome", " "))
        assertEquals("App", where(null, "poki.com"))
        assertEquals("Picture-in-Picture", where(null, null, pip = true))
        val stored = mapOf(
            "" to "App", "TICK" to "App", "COUNT_ONLY" to "Count-Only", "TICK|" to "App", "TICK||" to "App",
            "TICK|Chrome|" to "Chrome", "TICK||poki.com" to "poki.com", "TICK|pip" to "Picture-in-Picture",
            "COUNT_ONLY|Chrome|youtu.be|x" to "Chrome • youtu.be"
        )
        stored.forEach { (source, label) -> assertEquals(source, label, UsageSessionAggregator.formatWhereLabel(source)) }
    }

    @Test
    fun oneAppInTwoPlaces_givesTwoSessionsAndBothPlaces() = runBlocking {
        use("game", at(today, 10, 5), 5 * minute)
        use("game", at(today, 10, 7), 2 * minute, "TICK|PiP")
        val report = UsageSessionAggregator.today(dao, rule, at(today, 12), utc)
        assertEquals(listOf("Picture-in-Picture", "App"), report.sessions.map { it.whereLabel })
        assertEquals("App", report.appSummaries.single().whereLabel)
        assertEquals("App, Picture-in-Picture", report.placesOf("game"))
        assertEquals("TICK|PiP", report.sessions.first().sourceTag)
    }

    // --- When ---

    @Test
    fun aLongDayIsCountedInFull() = runBlocking {
        // Four hours of ticks are 9,600 rows, more than the plain journal query returns.
        repeat(9_600) { use("game", at(today, 10) + (it + 1) * 1_500L, 1_500L) }
        assertEquals(5_000, dao.getUsageJournal(rule.ruleId, "${today}_H4_UTC").size)
        val report = UsageSessionAggregator.today(dao, rule, at(today, 20), utc)
        assertEquals(4 * 60 * minute, report.totalMs)
        val session = report.sessions.single()
        assertEquals(at(today, 10) to at(today, 14), session.startUtcMs to session.endUtcMs)
    }

    @Test
    fun sevenDays_startAtTheReset_andOutliveAChangedReset() = runBlocking {
        use("night", at(today, 3), 10 * minute) // Before the reset at 04:00, so it belongs to yesterday.
        use("game", at(today, 9), 5 * minute)
        use("old", at(today.minusDays(6), 9), 3 * minute, r = rule.copy(resetHour = 6, zoneId = "Asia/Kolkata"))
        use("gone", at(today.minusDays(7), 9), 3 * minute)
        val days = UsageSessionAggregator.recentDays(dao, rule, at(today, 12), zoneId = utc)
        assertEquals((0L..6L).map(today::minusDays), days.map { it.date })
        assertEquals(listOf(5L, 10L, 0L, 0L, 0L, 0L, 3L), days.map { it.report.totalMs / minute })
        assertEquals(at(today, 4) to at(today.plusDays(1), 4), days[0].startUtcMs to days[0].endUtcMs)
        val atNight = UsageSessionAggregator.recentDays(dao, rule, at(today, 3, 30), zoneId = utc)
        assertEquals(today.minusDays(1), atNight.first().date)
    }

    @Test
    fun durationsAreReadable() {
        assertEquals(
            listOf("<1m", "1m", "59m", "1h", "2h 5m"),
            listOf(59_999L, minute, 59 * minute, 60 * minute, 125 * minute).map(::formatUsageDuration)
        )
    }

    // --- The view ---

    @Test
    fun theDaySwitcherShowsAppsTimesAndPlaces() {
        runBlocking {
            use("webgame:m.youtube.com", at(today, 10), 30 * minute, web)
            use("com.example.racer", at(today.minusDays(1), 18), 12 * minute)
        }
        val days = runBlocking { UsageSessionAggregator.recentDays(dao, rule, at(today, 12), zoneId = utc) }
        compose.setContent { UsageTimeContent(days) }
        compose.onNodeWithContentDescription("Today, 30m").assertIsSelected()
        compose.onNodeWithText("Chrome • m.youtube.com • 1 session").assertIsDisplayed()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("YouTube (Browser) • Chrome • m.youtube.com"))

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1 app • 1 session"))
        compose.onNodeWithContentDescription("Thursday 14 January, 12m").performClick().assertIsSelected()
        compose.onNodeWithText("App • 1 session").assertIsDisplayed()
        compose.onAllNodesWithText("m.youtube.com", substring = true).assertCountEquals(0)

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1 app • 1 session"))
        compose.onNodeWithContentDescription("Wednesday 13 January, no use").performClick()
        compose.onNodeWithText("No limited app was used on this day.").assertIsDisplayed()
    }

    @Test
    fun theConsoleOpensTheUsageView_forEveryLink() {
        val request = androidx.compose.runtime.mutableIntStateOf(1)
        compose.setContent {
            LockoutRoute(usageAccessGranted = true, openUsage = true, navigationRequest = request.intValue)
        }
        fun isOpen() = compose.onAllNodesWithText("Rules").fetchSemanticsNodes().isEmpty()
        compose.onNodeWithText("How Time Was Spent").assertIsDisplayed()
        assertTrue(isOpen())
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitOnMain(5_000) { !isOpen() }
        request.intValue = 2
        compose.waitOnMain(5_000) { isOpen() }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitOnMain(5_000) { !isOpen() }
    }

    // --- The evening summary ---

    private val manager get() = shadowOf(context.getSystemService(NotificationManager::class.java))

    private fun wrapUp(hour: Int, date: LocalDate = today) =
        runBlocking { DailyWrapUpNotifier.maybePostWrapUp(context, dao, rule, at(date, hour), utc) }

    private fun allow() = shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun theSummaryComesOnceInTheEvening_andLeadsToTheUsageView() {
        allow()
        runBlocking { use("webgame:poki.com", at(today, 15), 65 * minute, "TICK|Chrome|poki.com") }
        assertFalse(wrapUp(19))
        assertTrue(wrapUp(20))
        assertFalse(wrapUp(21))
        val shown = manager.getNotification(DailyWrapUpNotifier.NOTIF_ID)
        assertEquals("Today's Focus Wrap-Up • 1h 5m", shown.extras.getString("android.title"))
        assertEquals("Top: poki.com (1h 5m • Chrome • poki.com)", shown.extras.getString("android.text"))
        assertFalse(shown.publicVersion.extras.toString().contains("poki"))
        assertEquals(NotificationManager.IMPORTANCE_LOW, context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(GuardChannels.WRAP_UP.id).importance)
        assertTrue(shown.contentIntent.isImmutable)
        val target = shadowOf(shown.contentIntent).savedIntent
        assertEquals(GuardMainActivity::class.java.name, target.component!!.className)
        assertEquals("usage", target.getStringExtra("navigate_to"))
    }

    @Test
    fun aSummaryThatCouldNotBeShown_isNotLost() {
        runBlocking { use("game", at(today, 15), 5 * minute) }
        assertFalse(wrapUp(20))
        assertNull(manager.getNotification(DailyWrapUpNotifier.NOTIF_ID))
        allow()
        manager.setNotificationsEnabled(false)
        assertFalse(wrapUp(20))
        manager.setNotificationsEnabled(true)
        assertTrue(wrapUp(20))
    }

    @Test
    fun noSummaryWithoutUse_orWhenSwitchedOff() {
        allow()
        assertFalse(wrapUp(20))
        runBlocking { use("game", at(today, 15), 5 * minute) }
        DailyWrapUpNotifier.setEnabled(context, false)
        assertFalse(wrapUp(20))
        DailyWrapUpNotifier.setEnabled(context, true)
        assertTrue(wrapUp(20))
    }

    @Test
    fun theMonitorPostsIt_alsoWhenNoGameIsOpen() = runBlocking {
        allow()
        val evening = LocalDate.of(2027, 1, 15).atTime(21, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        android.os.SystemClock.setCurrentTimeMillis(evening)
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        use("game", now - minute, 5 * minute)
        DailyWrapUpNotifier.check(context, nowElapsedMs = 1_000L)
        val hour = java.time.Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour
        assertEquals(hour >= DailyWrapUpNotifier.FIRST_HOUR, manager.getNotification(DailyWrapUpNotifier.NOTIF_ID) != null)
    }

    // --- Readiness ---

    @Test
    fun healthReportsNotificationsThatCannotAppear() {
        fun health() = ProtectionHealthMonitor.evaluate(context, true, true, true, 0L)
        assertTrue("NOTIFICATIONS_DISABLED" in health().degradedReasons)
        assertFalse(health().postNotificationsGranted)
        allow()
        assertFalse("NOTIFICATIONS_DISABLED" in health().degradedReasons)
        assertTrue(health().postNotificationsGranted)
        manager.setNotificationsEnabled(false)
        assertTrue("NOTIFICATIONS_DISABLED" in health().degradedReasons)
    }

    @Test
    @Config(sdk = [30])
    fun beforeAndroid13_onlyTheSwitchInSettingsCounts() {
        assertTrue(NotificationAccess.isOn(context))
        assertFalse(NotificationAccess.canAsk(compose.activity))
        manager.setNotificationsEnabled(false)
        assertFalse(NotificationAccess.isOn(context))
    }

    @Test
    fun theFirstTapAsks_andLaterOnesOpenSettings() {
        val activity = compose.activity
        assertTrue(NotificationAccess.canAsk(activity))
        NotificationAccess.markAsked(context)
        assertFalse("Android would answer without a dialog", NotificationAccess.canAsk(activity))
        shadowOf(context.packageManager)
            .setShouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS, true)
        assertTrue(NotificationAccess.canAsk(activity))
        val settings = NotificationAccess.settingsIntent(context)
        assertEquals(context.packageName, settings.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
        assertNotNull(settings.action)
    }

    @Test
    fun theConsoleHasTheNewControls() {
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 2) }
        val list = compose.onNode(hasScrollToNodeAction())
        for (text in listOf("Show the time left before a game starts", "Evening summary")) {
            list.performScrollToNode(hasText(text))
            compose.onNodeWithText(text).performClick()
        }
        // Without a PIN nothing asks for an unlock.
        compose.waitOnMain(5_000) { !GameLaunchPromptManager.isEnabled(context) && !DailyWrapUpNotifier.isEnabled(context) }
        list.performScrollToNode(hasText("Add Home Screen Widget"))
        compose.onNodeWithText("Add Home Screen Widget").performClick()
        list.performScrollToNode(hasText("does not let apps add widgets", substring = true))
    }
}

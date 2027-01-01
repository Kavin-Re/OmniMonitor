package com.omnimonitor.app.core.monitoring

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import com.omnimonitor.app.core.notifications.OmniAlerts
import com.omnimonitor.app.core.rules.AutomationRulesEngine
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.feature.dataplan.DataPlanBurnRate
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.notifications.NotificationDuplicateFilter
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TelemetryHubTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = AppDatabase.getInstance(context)
    private val prefs = DataPlanPreferences(context)
    private val zone = ZoneId.of("UTC")
    private val mb = 1024L * 1024L

    @Before
    fun setUp() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AutomationRulesEngine.builtInRecipes.forEach { AutomationRulesEngine.setRecipeEnabled(context, it.id, false) }
    }

    @After
    fun tearDown() {
        db.close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun sample(at: Long = 0L, mobile24h: Long = 0L, access: Boolean = true, hotspot: Boolean? = null) = LiveSample(
        takenAtElapsedMs = at,
        network = NetworkSnapshot(mobileBytes24h = mobile24h, hasUsagePermission = access),
        battery = BatterySnapshot(levelPercent = 50, statusLabel = "Discharging"),
        radio = RadioSnapshot(activeTransport = "Cellular"),
        hotspot = HotspotSnapshot(isApEnabled = hotspot)
    )

    private fun notifications() =
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java)).allNotifications
            .map { shadowOf(it).contentTitle.toString() }

    @Test
    fun samplingStopsWhenNobodyListensAndSurvivesAFailure() = runTest {
        var taken = 0
        val hub = TelemetryHub(
            backgroundScope, { testScheduler.currentTime },
            measure = { taken++; if (taken == 2) error("sensor busy"); sample(testScheduler.currentTime) }, record = {}
        )
        advanceTimeBy(60_000)
        assertEquals(0, taken)
        val screen = launch { hub.live.collect {} }
        val service = launch { hub.live.collect {} }
        advanceTimeBy(15_000)
        assertEquals(10, taken)
        screen.cancel()
        service.cancel()
        advanceTimeBy(TelemetryHub.KEEP_ALIVE_MS + 1_600)
        val afterGrace = taken
        advanceTimeBy(600_000)
        assertEquals(afterGrace, taken)
    }

    @Test
    fun aDarkScreenIsMeasuredOnceAMinute_unlessABrowserIsWatching() = runTest {
        val at = mutableListOf<Long>()
        val screen = MutableStateFlow(true)
        val hub = TelemetryHub(
            backgroundScope, { testScheduler.currentTime }, { at += testScheduler.currentTime; sample(testScheduler.currentTime) }, {}, screenOn = screen
        )
        backgroundScope.launch { hub.live.collect {} }
        advanceTimeBy(2_000)
        screen.value = false
        advanceTimeBy(300_000)
        assertEquals(listOf(0L, 1_500L, 3_000L, 63_000L, 123_000L, 183_000L, 243_000L), at)
        screen.value = true
        runCurrent()
        assertEquals("at once when the screen comes on", 302_000L, at.last())
        screen.value = false
        hub.watchedRemotely.value = true
        val before = at.size
        advanceTimeBy(15_000)
        assertEquals(before + 9, at.size)
    }

    @Test
    fun aOneTimeReaderReusesAFreshSample() = runTest {
        var taken = 0
        val hub = TelemetryHub(backgroundScope, { testScheduler.currentTime }, { taken++; sample(testScheduler.currentTime) }, {})
        repeat(5) { hub.current() }
        assertEquals(1, taken)
        advanceTimeBy(10_000)
        hub.current()
        assertEquals(2, taken)
        runCurrent()
    }

    private fun recorder() = TelemetryRecorder(
        db, TimelineRepository(context, db, prefs), MonitoringCoordinator(context, prefs, db),
        RecipeRunner(context, db, prefs, { emptyMap() }, { true })
    )

    @Test
    fun recordsWhatWasMeasuredOncePerInterval() = runBlocking {
        val recorder = recorder()
        repeat(20) { recorder.record(sample(at = it * 1_500L, mobile24h = 100 * mb)) }
        recorder.record(sample(at = 45_000L, access = false))
        val rows = db.sampleDao().networkBetween(0, Long.MAX_VALUE)
        assertEquals(listOf(100 * mb, null), rows.map { it.mobileBytes24h })
        // The battery did not change, so the timeline mentions it once.
        val events = db.timelineDao().queryBetween(0, Long.MAX_VALUE)
        assertEquals(1, events.count { it.eventType == "BATTERY" })
        assertEquals(2, db.sampleDao().recentBatterySamples(10).size)
    }

    @Test
    fun radioRegistersOneCallbackHoweverOftenItIsRead() {
        val radio = RadioTelemetry(context)
        repeat(200) { radio.sample() }
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
        assertTrue(shadowOf(manager).networkCallbacks.size <= 1)
    }

    @Test
    fun warnsAgainInTheNextBillingCycle() = runBlocking {
        prefs.updateDataPlan(1_000, 10_000, 5, warnAt80 = true, warnAt100 = true)
        val coordinator = MonitoringCoordinator(context, prefs, db)
        suspend fun use(day: LocalDate, usedMb: Long) = coordinator.checkDataPlanAlerts(PlanUsage(day, usedMb * mb, null))
        val june = LocalDate.of(2027, 6, 5)
        use(june, 850)
        use(june, 860)
        assertEquals(80, prefs.settings.first().lastWarnedCyclePercent)
        use(june, 1_200)
        assertEquals(listOf("Mobile data limit reached"), notifications())
        use(june.plusMonths(1), 10)
        use(june.plusMonths(1), 850)
        assertEquals(listOf("Mobile data at 85%"), notifications())
        // A bigger plan starts again from the beginning.
        prefs.updateDataPlan(2_000, 10_000, 5, warnAt80 = true, warnAt100 = true)
        assertNull(prefs.settings.first().lastWarnedCycleKey)
    }

    @Test
    fun billingCycleStartsOnTheChosenDay() {
        fun start(date: String, day: Int) = DataPlan.cycleStart(ZonedDateTime.parse("${date}T10:00:00Z"), day).toString()
        assertEquals("2027-03-05", start("2027-03-05", 5))
        assertEquals("2027-02-05", start("2027-03-04", 5))
        assertEquals("2026-12-28", start("2027-01-01", 31))
    }

    @Test
    fun dataPlanComparesTheWholeCycleWithTheQuota() {
        val used = 20 * 300 * mb
        assertTrue(DataPlanBurnRate.usedShare(used, 5_120) >= 1f)
        val state = OmniUiState(
            dataPlanSettings = DataPlanSettings(mobileQuotaMb = 5_120),
            network = NetworkSnapshot(mobileBytes24h = 300 * mb),
            planUsage = PlanUsage(LocalDate.of(2027, 3, 1), used, null)
        )
        assertTrue(IntelligenceEngine.evaluate(state).insights.any { it.ruleId == "#105" })
    }

    @Test
    fun aDownloadOrSongIsRecordedOnce() {
        var now = 0L
        val filter = NotificationDuplicateFilter { now }
        val progress = (1..100).count { now += 1_000; filter.isNew("dl", "file.zip", "$it%", changesOften = true) }
        assertEquals(1, progress)
        filter.onRemoved("dl")
        assertTrue(filter.isNew("dl", "file.zip", "1%", changesOften = true))
        val chat = listOf("Hi" to 0L, "Hi" to 5_000L, "How are you" to 1_000L, "Hi" to 31_000L)
            .count { (text, wait) -> now += wait; filter.isNew("chat", "Ann", text, changesOften = false) }
        assertEquals(3, chat)
    }

    private val games = mutableMapOf("a" to "Chess")
    private var screenOn = true
    private val recipes = RecipeRunner(context, db, prefs, { games.toMap() }, { screenOn })

    private fun runAt(time: String, sample: LiveSample = sample()) = runBlocking {
        recipes.run(sample, ZonedDateTime.parse("${time}Z").toInstant().toEpochMilli(), zone)
    }

    @Test
    fun hotspotWatchNotifiesOnceAfterHalfAnHour() {
        for (minute in 0..31) runAt("2027-03-01T10:%02d:00".format(minute), sample(hotspot = true))
        assertTrue(notifications().isEmpty()) // Switched off in Settings.
        AutomationRulesEngine.setRecipeEnabled(context, "hotspot_watch", true)
        for (minute in 0..50) runAt("2027-03-01T11:%02d:00".format(minute), sample(hotspot = true))
        assertEquals(listOf("Hotspot still on"), notifications())
    }

    @Test
    fun nightGuardRemindsOncePerNight() {
        AutomationRulesEngine.setRecipeEnabled(context, "night_guard", true)
        runAt("2027-03-01T22:29:00")
        assertTrue(notifications().isEmpty())
        runAt("2027-03-01T22:31:00")
        assertEquals(1, notifications().size)
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        screenOn = false
        runAt("2027-03-01T23:00:00")
        screenOn = true
        runAt("2027-03-02T01:00:00")
        assertTrue(notifications().isEmpty())
        runAt("2027-03-02T12:00:00")
        runAt("2027-03-02T22:45:00")
        assertEquals(1, notifications().size)
    }

    @Test
    fun newGamesAndCheckInsAreAnnouncedOnce() {
        AutomationRulesEngine.setRecipeEnabled(context, "new_game_catch", true)
        AutomationRulesEngine.setRecipeEnabled(context, "daily_checkin", true)
        runAt("2027-03-01T10:45:00")
        assertTrue(notifications().isEmpty())
        games["b"] = "Racer"
        repeat(3) { runAt("2027-03-01T10:5$it:00") }
        assertEquals(listOf("New game installed"), notifications())
        repeat(3) { runAt("2027-03-01T21:0$it:00") }
        assertEquals(setOf("New game installed", "Evening check-in"), notifications().toSet())
        assertEquals(2, notifications().size)
    }

    private fun allowNotifications(on: Boolean) = shadowOf(context as android.app.Application).run {
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (on) grantPermissions(permission) else denyPermissions(permission)
    }

    @Test
    fun warningsNobodyCouldSee_areStillDueWhenNotificationsAreAllowed() = runBlocking {
        prefs.updateDataPlan(1_000, 10_000, 5, warnAt80 = true, warnAt100 = true)
        val coordinator = MonitoringCoordinator(context, prefs, db)
        val usage = PlanUsage(LocalDate.of(2028, 6, 5), 850 * mb, null)
        allowNotifications(false)
        repeat(2) {
            coordinator.checkDataPlanAlerts(usage)
            coordinator.checkBatteryHealthAlert(81, isPlugged = true)
        }
        assertNull(prefs.settings.first().lastWarnedCycleKey)
        assertTrue(notifications().isEmpty())
        allowNotifications(true)
        repeat(2) {
            coordinator.checkDataPlanAlerts(usage)
            coordinator.checkBatteryHealthAlert(81, isPlugged = true)
        }
        assertEquals(listOf("Battery at 81%", "Mobile data at 85%"), notifications().sorted())
        // The worker often runs in a new process. The same charge is not news again, the next one is.
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        MonitoringCoordinator(context, prefs, db).checkBatteryHealthAlert(90, isPlugged = true)
        assertTrue(notifications().isEmpty())
        coordinator.checkBatteryHealthAlert(70, isPlugged = false)
        coordinator.checkBatteryHealthAlert(80, isPlugged = true)
        assertEquals(listOf("Battery at 80%"), notifications())
    }

    @Test
    fun recipesNobodyCouldSee_areToldOnceNotificationsAreAllowed() {
        for (id in listOf("night_guard", "new_game_catch", "daily_checkin")) AutomationRulesEngine.setRecipeEnabled(context, id, true)
        runAt("2028-03-01T20:00:00")
        games["c"] = "Golf"
        allowNotifications(false)
        runAt("2028-03-01T22:35:00")
        assertTrue(notifications().isEmpty())
        allowNotifications(true)
        repeat(3) { runAt("2028-03-01T22:4$it:00") }
        assertEquals(listOf("Evening check-in", "New game installed", "Time to wind down"), notifications().sorted())
    }
}

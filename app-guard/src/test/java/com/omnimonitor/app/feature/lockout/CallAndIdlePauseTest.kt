package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardNotificationListenerService
import com.omniguard.app.IncomingCallNotices
import com.omnimonitor.app.core.database.AppDatabase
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
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock

/** Calls and the "Still playing?" question must never turn into a way to play without the timer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CallAndIdlePauseTest {
    @get:Rule(order = 0) val state = GuardStateRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val game = "com.supercell.test"
    private val dialer = "com.google.android.dialer"
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val starter = BlockerLauncher.starter
    private val launched = mutableListOf<Intent>()

    @Before
    fun setUp() = runBlocking {
        SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        BlockerLauncher.starter = { _, intent -> launched += intent }
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(context).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        UrlBarGamingWatcher.onServiceStarted()
        GameLaunchPromptManager.setEnabled(context, false)
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        dao.upsertRule(dao.getRule(pool)!!.copy(enabled = true, dailyBudgetMs = 10 * 60 * 60_000L, maxSessionMs = 0L, zoneId = "UTC"))
        GameLockoutCoordinator.setAppPoolMembership(context, pool, game, true)
        Unit
    }

    @After
    fun tearDown() {
        UrlBarGamingWatcher.onServiceStopped()
        BlockerLauncher.starter = starter
        ShadowSettings.setCanDrawOverlays(false)
        call(TelephonyManager.CALL_STATE_IDLE)
        audio(AudioManager.MODE_NORMAL)
    }

    private fun call(callState: Int) = shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(callState)
    private fun audio(mode: Int) { context.getSystemService(AudioManager::class.java).mode = mode }
    private suspend fun usedSeconds() = UsageAccumulator.current(
        dao, pool, LockPolicyEngine.computeCycleKey(TrustedTimeClock.now(context = context).trustedUtcMs, "UTC", dao.getRule(pool)!!.resetHour)
    )?.usedMs.let { (it ?: 0L) / 1_000L }

    /** [front] opened as Android reports it. */
    private fun open(front: String) {
        val usage = shadowOf(context.getSystemService(android.app.usage.UsageStatsManager::class.java))
        opened?.let { usage.addEvent(it, System.currentTimeMillis(), android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED) }
        usage.addEvent(front, System.currentTimeMillis(), android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED)
        opened = front
    }
    private var opened: String? = null

    private suspend fun tick(vararg shown: String) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_500))
        UrlBarGamingWatcher.interactiveWindowPackages = shown.toSet()
        GameLockoutCoordinator.tickEnforcement(context)
    }

    private suspend fun play(minutes: Int, vararg shown: String): Long {
        val before = usedSeconds()
        repeat(minutes * 40) { tick(*shown) }
        return usedSeconds() - before
    }

    private fun seconds(n: Int) = repeat(n) {
        compose.mainClock.advanceTimeBy(1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    @Test
    fun aGameBehindACall_countsAsAlways() = runBlocking {
        open(game)
        play(1, game)
        call(TelephonyManager.CALL_STATE_OFFHOOK)
        audio(AudioManager.MODE_IN_CALL)
        assertEquals(600L, play(10, game))
        // The time is up during the call: the lock opens too.
        dao.upsertRule(dao.getRule(pool)!!.copy(dailyBudgetMs = 0L))
        launched.clear()
        tick(game)
        assertTrue(launched.any { it.hasExtra(LockedAppActivity.EXTRA_RULE_ID) })
    }

    @Test
    fun theCallOnTheScreen_isNotCounted_butAGameBesideItIs() = runBlocking {
        open(game)
        play(1, game)
        open(dialer)
        call(TelephonyManager.CALL_STATE_OFFHOOK)
        tick(dialer)
        assertEquals(0L, play(2, dialer))
        assertTrue("split screen", play(2, dialer, game) >= 115L)
    }

    @Test
    fun ringing_coversTheGame_andPausesItsTimer() = runBlocking {
        open(game)
        play(1, game)
        launched.clear()
        call(TelephonyManager.CALL_STATE_RINGING)
        val before = usedSeconds()
        tick(game)
        assertEquals(before, usedSeconds())
        assertTrue(launched.single().getBooleanExtra(LockedAppActivity.EXTRA_CALL_PAUSE, false))
        // The page of the phone app is never covered.
        launched.clear()
        open(dialer)
        tick(dialer)
        assertEquals(emptyList<Intent>(), launched)
    }

    @Test
    fun theCallPage_closesWhenTheRingingEnds() {
        call(TelephonyManager.CALL_STATE_RINGING)
        ActivityScenario.launch<LockedAppActivity>(LockedAppActivity.callPauseIntent(context, game)).use { scenario ->
            var page: LockedAppActivity? = null
            scenario.onActivity { page = it }
            seconds(2)
            compose.onNodeWithText("Show Call").assertIsDisplayed()
            call(TelephonyManager.CALL_STATE_OFFHOOK)
            seconds(1)
            assertTrue(page!!.isFinishing)
        }
    }

    private fun notification(type: Int, fullScreen: Boolean = false, category: String = Notification.CATEGORY_CALL): StatusBarNotification {
        val built = Notification.Builder(context, "calls").setSmallIcon(1).setCategory(category).build()
        if (type != 0) built.extras.putInt("android.callType", type)
        if (fullScreen) built.fullScreenIntent = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        return StatusBarNotification("com.whatsapp", "com.whatsapp", 7, null, 1, 0, 0, built, Process.myUserHandle(), 0L)
    }

    @Test
    fun callsThatOnlyTheirAppRingsFor_areNoticed_untilAnsweredOrForgotten() = runBlocking {
        val calls = IncomingCallNotices()
        calls.onPosted(notification(type = 1), 1_000L)
        assertTrue(calls.isRinging(2_000L))
        calls.onPosted(notification(type = 1), 80_000L)
        assertFalse("left behind", calls.isRinging(1_000L + IncomingCallNotices.MAX_RING_MS))
        calls.onPosted(notification(type = 2), 3_000L)
        assertFalse("answered", calls.isRinging(3_000L))
        calls.onPosted(notification(type = 0, fullScreen = true), 1_000L)
        assertTrue("older apps", calls.isRinging(2_000L))
        calls.onRemoved(notification(type = 0).key)
        assertFalse(calls.isRinging(2_000L))
        calls.onPosted(notification(type = 0, fullScreen = true, category = Notification.CATEGORY_ALARM), 1_000L)
        assertFalse("an alarm", calls.isRinging(2_000L))

        open(game)
        tick(game)
        launched.clear()
        GuardNotificationListenerService.incomingCalls.onPosted(notification(type = 1))
        tick(game)
        assertTrue(launched.single().getBooleanExtra(LockedAppActivity.EXTRA_CALL_PAUSE, false))
    }

    @Test
    fun homeDuringTheCountdown_neverGivesFreePlay() {
        IdlePauseDetector.setEnabled(context, true)
        ActivityScenario.launch<LockedAppActivity>(LockedAppActivity.idleCheckIntent(context, game)).use { scenario ->
            seconds(3)
            scenario.moveToState(Lifecycle.State.STARTED)
            runBlocking { open(game); tick(game) }
            seconds(12)
            assertFalse("only paused", IdlePauseDetector.isPhoneLeftIdle(context, game))
            var page: LockedAppActivity? = null
            scenario.onActivity { page = it }
            scenario.moveToState(Lifecycle.State.CREATED)
            seconds(12)
            assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, game))
            assertTrue("the page does not wait in the background", page!!.isFinishing)
        }
        runBlocking {
            tick(game)
            assertEquals(600L, play(10, game))
        }
    }

    @Test
    fun nobodyAnswers_pausesUntilTheGameIsTouched() {
        IdlePauseDetector.setEnabled(context, true)
        ActivityScenario.launch<LockedAppActivity>(LockedAppActivity.idleCheckIntent(context, game)).use {
            seconds(11)
            compose.onNodeWithText("Resume Game").assertIsDisplayed()
            assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, game))
        }
        assertFalse("the page is gone", IdlePauseDetector.isPhoneLeftIdle(context, game))

        IdlePauseDetector.setForegroundGame(context, game)
        IdlePauseDetector.markConfirmedIdle("another.game")
        assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, game))
        for (sign in listOf<() -> Unit>(
            { IdlePauseDetector.recordUiInteraction(game) },
            { IdlePauseDetector.recordMotion(0f, 0f, 9.8f); IdlePauseDetector.recordMotion(5f, 0f, 9.8f) }
        )) {
            IdlePauseDetector.markConfirmedIdle(game)
            assertTrue(IdlePauseDetector.isPhoneLeftIdle(context, game))
            sign()
            assertFalse(IdlePauseDetector.isPhoneLeftIdle(context, game))
        }
    }

    @Test
    fun aSecondQuestion_startsNew() {
        ActivityScenario.launch<LockedAppActivity>(LockedAppActivity.idleCheckIntent(context, game)).use { scenario ->
            seconds(11)
            compose.onNodeWithText("Resume Game").assertIsDisplayed()
            scenario.onActivity { activity ->
                LockedAppActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
                    .invoke(activity, LockedAppActivity.idleCheckIntent(context, game))
            }
            seconds(1)
            compose.onNodeWithText("Still playing?").assertIsDisplayed()
        }
    }

    @Test
    fun yesImStillPlaying_lastsFifteenMinutes_alsoThoughTheQuestionCoveredTheGame() = runBlocking {
        IdlePauseDetector.setEnabled(context, true)
        suspend fun secondsUntilAsked(): Double {
            launched.clear()
            for (i in 1..800) {
                tick(game)
                IdlePauseDetector.recordMotion(0f, 0f, 9.8f)
                if (launched.any { it.getBooleanExtra(LockedAppActivity.EXTRA_IDLE_CHECK, false) }) return i * 1.5
            }
            return -1.0
        }
        open(game)
        assertEquals(120.0, secondsUntilAsked(), 5.0)
        open(context.packageName)
        tick(context.packageName)
        IdlePauseDetector.snoozeAfterActiveConfirm(game)
        open(game)
        assertEquals(900.0, secondsUntilAsked(), 5.0)
    }

    @Test
    fun aSensorThatWentSilent_isNotAPhoneThatLiesStill() {
        IdlePauseDetector.setEnabled(context, true)
        IdlePauseDetector.setForegroundGame(context, game, 1_000L)
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, 1_000L)
        assertFalse(IdlePauseDetector.isIdlePromptDue(context, 200_000L, game, true))
        IdlePauseDetector.recordMotion(0f, 0f, 9.8f, 199_000L)
        assertTrue(IdlePauseDetector.isIdlePromptDue(context, 200_000L, game, true))
    }

    @Test
    fun onlyGamesAreAskedAbout() {
        fun install(name: String, category: Int) = shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.category = category }
        })
        install("some.game", ApplicationInfo.CATEGORY_GAME)
        install("in.startv.hotstar", ApplicationInfo.CATEGORY_VIDEO)
        install("app.revanced.android.youtube", ApplicationInfo.CATEGORY_UNDEFINED)
        assertTrue(IdlePauseDetector.canBeLeftIdle(context, "some.game"))
        for (other in listOf("in.startv.hotstar", "app.revanced.android.youtube", "not.installed", "webgame:poki.com", "com.android.chrome"))
            assertFalse(other, IdlePauseDetector.canBeLeftIdle(context, other))
    }
}

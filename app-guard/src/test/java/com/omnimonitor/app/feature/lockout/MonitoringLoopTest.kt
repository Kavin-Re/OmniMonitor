package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents.Event
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.usage.UsageTransition
import kotlinx.coroutines.flow.first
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MonitoringLoopTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val t0 = 1_800_000_000_000L
    private val minute = 60_000L

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
    }

    private class Phone {
        val events = mutableListOf<UsageTransition>()
        val ranges = mutableListOf<Long>()
        val cursor = ForegroundEventCursor()

        fun add(pkg: String, type: Int, at: Long) { events += UsageTransition(pkg, "$pkg.Main", type, at) }

        fun look(wall: Long, elapsed: Long, trusted: Long = wall) =
            cursor.update(wall, trusted, elapsed) { start, end ->
                ranges += end - start
                events.filter { it.timestampMs in start until end }
            }
    }

    @Test
    fun laterTicksReadOnlyTheLastSeconds() {
        val phone = Phone()
        phone.add("game", Event.ACTIVITY_RESUMED, t0 - 3 * 60 * minute)
        assertEquals("game", phone.look(t0, 1_000_000).latest)
        assertEquals("game", phone.look(t0 + 1_500, 1_001_500).latest)
        assertEquals(ForegroundEventCursor.FIRST_LOOK_BACK_MS, phone.ranges[0])
        assertTrue(phone.ranges[1] <= 4_000)
    }

    @Test
    fun aLateEventInsideTheOverlapStillCounts() {
        val phone = Phone()
        phone.add("home", Event.ACTIVITY_RESUMED, t0 - minute)
        phone.look(t0, 1_000_000)
        phone.add("home", Event.ACTIVITY_PAUSED, t0 - 1_000)
        phone.add("game", Event.ACTIVITY_RESUMED, t0 - 900)
        val now = phone.look(t0 + 500, 1_000_500)
        assertEquals("game", now.latest)
        assertEquals(setOf("game"), now.visible)
    }

    @Test
    fun turningTheClockBackDoesNotHideNewApps() {
        val phone = Phone()
        phone.add("home", Event.ACTIVITY_RESUMED, t0 - minute)
        phone.look(t0, 1_000_000)
        val back = t0 - 60 * minute
        phone.events.clear()
        phone.add("game", Event.ACTIVITY_RESUMED, back + 1_000)
        assertEquals("game", phone.look(back + 2_000, 1_002_000, trusted = t0 + 2_000).latest)
    }

    @Test
    fun ticksSlowDownOnlyWhenWindowChangesWakeThem() = runBlocking {
        GameLockoutCoordinator.resetReconcilerForTest()
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(GameLockoutCoordinator.SLOW_TICK_MS, GameLockoutCoordinator.nextTickDelayMs(context, wokenByWindows = true))
        assertEquals(GameLockoutCoordinator.FAST_TICK_MS, GameLockoutCoordinator.nextTickDelayMs(context, wokenByWindows = false))
    }

    private fun beat(utc: Long, uptime: Long, elapsed: Long = uptime, boot: Int = 1, updated: Long = 0L) =
        ProtectionHeartbeat.beat(context, utc, uptime, elapsed, boot, updated)

    @Test
    fun aKilledMonitorIsReportedButASleepingPhoneIsNot() {
        assertNull(beat(t0, 1 * minute))
        // Two hours pass on the clock, one minute of them awake.
        assertNull(beat(t0 + 120 * minute, 2 * minute, elapsed = 121 * minute))
        val gap = beat(t0 + 140 * minute, 20 * minute, elapsed = 141 * minute)
        assertEquals(ProtectionGap(t0 + 120 * minute, t0 + 140 * minute), gap)
    }

    @Test
    fun anAppUpdateIsNoReasonForAWarning() {
        beat(t0, 1 * minute)
        // Installed after one minute. The app runs again nine minutes later, when somebody opens it.
        assertNull(beat(t0 + 10 * minute, 11 * minute, updated = t0 + 1 * minute))
        // The same update does not excuse a later gap.
        assertNotNull(beat(t0 + 30 * minute, 31 * minute, updated = t0 + 1 * minute))
    }

    @Test
    fun aGapBeforeTheUpdateStillCounts_andALongOneAfterItToo() {
        beat(t0, 1 * minute)
        assertEquals(
            ProtectionGap(t0, t0 + 40 * minute), beat(t0 + 42 * minute, 43 * minute, updated = t0 + 40 * minute)
        )
        assertEquals(
            ProtectionGap(t0 + 42 * minute, t0 + 142 * minute), beat(t0 + 142 * minute, 143 * minute, updated = t0 + 43 * minute)
        )
    }

    @Test
    fun aRestartCountsOnlyWhenTheBootReceiverDidNotRun() {
        beat(t0, 60 * minute, boot = 1)
        ProtectionHeartbeat.resetForTest()
        assertNull(beat(t0 + 10 * minute, 1 * minute, boot = 2))
        ProtectionHeartbeat.resetForTest()
        val gap = beat(t0 + 100 * minute, 30 * minute, boot = 3)!!
        assertEquals(t0 + 70 * minute, gap.fromUtc)
    }

    @Test
    fun theParentIsToldOnceAboutAGap() = runBlocking {
        val secret = ByteArray(20) { (it + 1).toByte() }
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))
        val gap = ProtectionGap(t0, t0 + 18 * minute)
        val token = ParentCommandEngine.signProtectionGap(secret, ParentCommandEngine.getPairId(context), gap)
        assertNotNull(FamilyInbox.receive(context, token))
        assertNull(FamilyInbox.receive(context, token))
        assertNull(ParentCommandEngine.verifyProtectionGap(secret, token.replace("$t0", "${t0 - 1}")))
        val logged = AppDatabase.getInstance(context).lockDao().observeLockEvents(10).first().filter { it.eventType == "PROTECTION_GAP" }
        assertEquals(1, logged.size)
        assertTrue(logged.single().detail.orEmpty().contains(gap.describe()))
    }

    @Test
    fun anAppThatOpensWebPagesIsTreatedAsABrowser() {
        assertFalse(UrlBarGamingWatcher.isBrowser("org.example.unknownbrowser"))
        val component = ComponentName("org.example.unknownbrowser", "org.example.unknownbrowser.Main")
        val packages = shadowOf(context.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            }
        )
        UrlBarGamingWatcher.refreshBrowsers(context)
        assertTrue(UrlBarGamingWatcher.isBrowser("org.example.unknownbrowser"))
        assertNotNull(UrlBarGamingWatcher.inspectUrlText("org.example.unknownbrowser", "https://poki.com/en/g/x"))
        assertTrue(UrlBarGamingWatcher.looksLikeAddress("poki.com/en"))
        assertFalse(UrlBarGamingWatcher.looksLikeAddress("Play games at poki.com today"))
    }

    @Test
    fun settingsScreensAreRecognisedWithoutEnglishText() {
        val settings = "com.android.settings"
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "Bedienungshilfen TalkBack", "com.android.settings.Settings\$AccessibilitySettingsActivity"
            )
        )
        val titles = setOf("Entwickleroptionen")
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "Entwickleroptionen Speicher", "com.android.settings.SubSettings",
                screenTitle = "Entwickleroptionen", localizedSensitiveTitles = titles
            )
        )
        assertFalse(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "System Sprache Entwickleroptionen", "com.android.settings.SubSettings",
                screenTitle = "System", localizedSensitiveTitles = titles
            )
        )
    }
}

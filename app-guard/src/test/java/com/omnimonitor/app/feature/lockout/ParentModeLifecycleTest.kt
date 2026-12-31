package com.omnimonitor.app.feature.lockout

import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.usage.UsageEvents.Event
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardMonitorService
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.core.database.AppDatabase
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Parent Mode must end with the phone's lock, also when the phone slept, the app was restarted or nobody looked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ParentModeLifecycleTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val game = setOf("com.example.racer")
    private val keyguard get() = shadowOf(context.getSystemService(KeyguardManager::class.java))

    @Before
    fun setUp() {
        SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    private fun tick(
        at: Long, on: Boolean = true, locked: Boolean = false, visible: Set<String>? = game, home: Set<String>? = setOf("home")
    ) = ParentModeManager.evaluateAndTick(context, at, on, locked, visible, home)

    @Test
    fun aLongScreenOffEndsIt_evenWhenNoTickRanMeanwhile() {
        ParentModeManager.startParentMode(context, 1_000L)
        ParentModeManager.onScreenOff(context, 5_000L)
        assertFalse(tick(605_000L))
        assertFalse(ParentModeManager.isActive(context, 605_000L))
    }

    @Test
    fun aShortScreenOffWithoutLockKeepsIt_andTheNextOneCountsAnew() {
        ParentModeManager.startParentMode(context, 1_000L)
        ParentModeManager.onScreenOff(context, 5_000L)
        assertTrue(tick(15_000L))
        ParentModeManager.onScreenOff(context, 30_000L)
        assertTrue(tick(40_000L))
    }

    @Test
    fun unlockingEndsIt_alsoWithinTheGrace() {
        ParentModeManager.startParentMode(context, 1_000L)
        ParentModeManager.onScreenOff(context, 5_000L)
        ParentModeManager.onScreenBack(context, 7_000L, wasUnlocked = true)
        assertFalse(ParentModeManager.isActive(context, 7_000L))

        ParentModeManager.startParentMode(context, 10_000L)
        ParentModeManager.onScreenOff(context, 11_000L, isKeyguardLocked = true)
        assertFalse(ParentModeManager.isActive(context, 11_000L))
    }

    @Test
    fun aScreensaverCountsAsScreenOff_thoughAndroidCallsThePhoneInteractive() {
        ParentModeManager.startParentMode(context, 1_000L)
        ParentModeManager.onScreenOff(context, 5_000L, isDream = true)
        assertTrue(tick(10_000L))
        assertFalse(tick(26_000L))
    }

    @Test
    fun omniGuardAndOtherAppsAreNotIdle_onlyTheHomeScreenIs() {
        ParentModeManager.startParentMode(context, 1_000L)
        assertTrue(tick(2_000L, visible = setOf(context.packageName)))
        assertTrue(tick(302_000L, visible = setOf(context.packageName)))
        assertTrue(tick(303_000L, visible = setOf("home")))
        assertTrue(tick(422_000L, visible = setOf("home")))
        assertFalse(tick(423_000L, visible = setOf("home")))
    }

    private fun allowUsageAccess() {
        val ops = context.getSystemService(AppOpsManager::class.java)
        shadowOf(ops).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, AppOpsManager.MODE_ALLOWED
        )
        assertTrue(PermissionChecker.hasUsageStatsPermission(context))
    }

    @Test
    fun afterARestartOfTheApp_itGoesOnOnlyWhenThePhoneStayedOn() {
        allowUsageAccess()
        val start = SystemClock.elapsedRealtime()
        ParentModeManager.startParentMode(context, start)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        ParentModeManager.forgetInMemoryForTest()
        assertTrue(ParentModeManager.isActive(context, start + 300_000L))

        // Locked and opened again while the app was not running.
        shadowOf(context.getSystemService(UsageStatsManager::class.java))
            .addEvent("android", System.currentTimeMillis() - 60_000L, Event.KEYGUARD_SHOWN)
        ParentModeManager.forgetInMemoryForTest()
        assertFalse(ParentModeManager.isActive(context, start + 300_000L))
    }

    @Test
    fun afterARestartOfTheApp_aSavedScreenOffEndsIt() {
        allowUsageAccess()
        val start = SystemClock.elapsedRealtime()
        ParentModeManager.startParentMode(context, start)
        ParentModeManager.onScreenOff(context, start + 1_000L)
        ParentModeManager.forgetInMemoryForTest()
        assertFalse(ParentModeManager.isActive(context, start + 2_000L))
    }

    @Test
    fun aLockEndsIt_alsoWhileNoLimitIsTurnedOn() = runBlocking {
        assertTrue(AppDatabase.getInstance(context).lockDao().getEnabledRules().isEmpty())
        ParentModeManager.startParentMode(context)
        GameLockoutCoordinator.tickEnforcement(context)
        assertTrue(ParentModeManager.isActive(context))
        keyguard.setKeyguardLocked(true)
        GameLockoutCoordinator.tickEnforcement(context)
        assertFalse(ParentModeManager.isActive(context))
        keyguard.setKeyguardLocked(false)
    }

    @Test
    fun theMonitorService_endsEverythingTheOwnerOpened_withTheScreen() {
        val controller = Robolectric.buildService(GuardMonitorService::class.java).create()
        fun send(action: String) {
            context.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            ParentModeManager.startParentMode(context)
            OwnerSession.open()
            OwnerSession.keepThroughPicker()
            send(Intent.ACTION_SCREEN_OFF)
            assertFalse("a file picker does not keep the session through a lock", OwnerSession.isActive())
            keyguard.setIsDeviceSecure(true)
            send(Intent.ACTION_USER_PRESENT)
            assertFalse(ParentModeManager.isActive(context))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun endNow_alsoEndsAnEarlierAdultSession() = runBlocking {
        SharedAppSessionManager.startAdultSession(context, "com.google.android.youtube", AdultSessionDuration.UNTIL_LOCK)
        ParentModeManager.startParentMode(context)
        ParentModeManager.endNow(context)
        assertFalse(ParentModeManager.isActive(context))
        assertNull(SharedAppSessionManager.getActiveAdultSession(context))
    }

    @Test
    fun theRightPinStartsIt_aWrongOneOrAChildsPhoneDoesNot() = runBlocking {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        assertFalse(ParentModeManager.unlock(context, "1111").authorized)
        assertFalse(ParentModeManager.isActive(context))
        assertTrue(ParentModeManager.unlock(context, "4829").authorized)
        assertTrue(ParentModeManager.isActive(context))
        val shown = shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(ParentModeManager.PARENT_MODE_NOTIF_ID)
        assertEquals("End Now", shown.actions.single().title)

        ParentModeManager.endParentMode(context)
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        assertFalse(ParentModeManager.unlock(context, "4829").authorized)
        assertFalse(ParentModeManager.isActive(context))
    }

    @Test
    fun parentMode_opensYoutubeAndWebGames_inTheSinkholeToo() {
        assertTrue(WebGameBlocking.shouldBlock("youtube.com"))
        assertTrue(WebGameBlocking.shouldBlock("poki.com"))
        ParentModeManager.startParentMode(context)
        assertFalse(WebGameBlocking.shouldBlock("youtube.com"))
        assertFalse(WebGameBlocking.shouldBlock("poki.com"))
        ParentModeManager.endParentMode(context)
        SharedAppSessionManager.startAdultSession(null, "webgame:youtube.com", AdultSessionDuration.UNTIL_LOCK)
        assertFalse(WebGameBlocking.shouldBlock("m.youtube.com"))
        assertTrue("the session is for YouTube only", WebGameBlocking.shouldBlock("poki.com"))
    }

    @Test
    fun aPhoneUsedTogether_trustsNoFingerprintByDefault() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        assertTrue(ParentModeManager.isChildSharesFingerprint(context))
    }
}

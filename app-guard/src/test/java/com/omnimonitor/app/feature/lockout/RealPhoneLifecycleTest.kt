package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardMonitorService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RealPhoneLifecycleTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val originalSession = WifiP2pSyncManager.flushSession

    @After
    fun tearDown() {
        WifiP2pSyncManager.flushSession = originalSession
        UrlBarGamingWatcher.onServiceStopped()
        AccessibilityKeeper.resetForTest()
    }

    @Test
    fun aFlushRunsTheSync_andDoesNotStartTheServiceAgain() {
        val ran = CountDownLatch(1)
        WifiP2pSyncManager.flushSession = { ran.countDown() }
        val controller = Robolectric.buildService(GuardMonitorService::class.java).create()
        val app = shadowOf(context as Application)
        while (app.nextStartedService != null) Unit
        controller.get().onStartCommand(Intent().setAction(GuardMonitorService.ACTION_FLUSH_P2P), 0, 1)
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        assertNull(generateSequence { app.nextStartedService }.firstOrNull { it.action == GuardMonitorService.ACTION_FLUSH_P2P })
        controller.destroy()
    }

    @Test
    fun requestsDuringASync_leadToOneMoreRound() = runBlocking {
        val rounds = AtomicInteger()
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        WifiP2pSyncManager.flushSession = {
            rounds.incrementAndGet()
            firstStarted.complete(Unit)
            release.await()
        }
        val first = async { WifiP2pSyncManager.flushNow(context) }
        firstStarted.await()
        repeat(5) { WifiP2pSyncManager.flushNow(context) }
        release.complete(Unit)
        withTimeout(5_000) { first.await() }
        assertEquals(2, rounds.get())
    }

    /** What NsdManager does on its own thread after unregisterServiceInfoCallback. A refusal there ends the app. */
    @Test
    fun nsdCallbacksAreAcceptedAfterTheSessionEnded() {
        WifiP2pSyncManager(context).stopDiscovery()
        val done = CountDownLatch(1)
        WifiP2pSyncManager.NSD_CALLBACKS.execute { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    private fun used(elapsed: Long, awake: Long = elapsed, counted: Boolean = true, screenOffAfter: Long? = null) =
        GameLockoutCoordinator.usedSinceLastTick(elapsed, awake, counted, screenOffAfter, limitedAppWasVisible = true)

    @Test
    fun sleepAndADarkScreenAreNotUse() {
        assertEquals(1_500L, used(1_500))
        assertEquals(15_000L, used(15_000))
        // The screen went off 400 ms after the last tick. The phone slept and came back without a lock screen.
        assertEquals(400L, used(45_000, awake = 2_000, screenOffAfter = 400))
        assertEquals(2_000L, used(3_600_000, awake = 2_000))
        assertEquals(GameLockoutCoordinator.FAST_TICK_MS, used(30_000, counted = false))
    }

    @Test
    fun aSwitchThatIsOnWithoutARunningServiceIsNotProtection() {
        val service = ComponentName(context, UrlBarGamingWatcherService::class.java).flattenToString()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, service)
        assertTrue(UrlBarGamingWatcher.isServiceEnabled(context))
        assertTrue(UrlBarGamingWatcher.isWorking(context, processAgeMs = 1_000))
        assertFalse(UrlBarGamingWatcher.isWorking(context, processAgeMs = 60_000))
        UrlBarGamingWatcher.onServiceStarted()
        assertTrue(UrlBarGamingWatcher.isWorking(context, processAgeMs = 60_000))
    }

    @Test
    fun aCrashedServiceIsSwitchedOffAndOn_butNotWhileItStarts() {
        val me = ComponentName(context, UrlBarGamingWatcherService::class.java).flattenToString()
        val talkBack = "com.google.talkback/.TalkBackService"
        val resolver = context.contentResolver
        fun listed() = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).split(':')
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        SelfProtection.setEnabled(context, true)
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "$talkBack:$me")
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertFalse(AccessibilityKeeper.restoreIfStopped(context, 100_000, isWorking = false))
        assertEquals(listOf(talkBack, me), listed())
        assertTrue(AccessibilityKeeper.restoreIfStopped(context, 111_000, isWorking = false))
        assertEquals(listOf(talkBack), listed())
        assertTrue(AccessibilityKeeper.restoreIfStopped(context, 112_500, isWorking = false))
        assertEquals(listOf(talkBack, me), listed())
        assertFalse(AccessibilityKeeper.restoreIfStopped(context, 114_000, isWorking = false))
        assertEquals(listOf(talkBack, me), listed())
    }

    @Test
    fun samsungKeepsAccessibilityPagesInItsOwnApp() {
        val own = OwnLabels("OmniGuard Shared", "OmniGuard Browser Watcher", "OmniGuard Media")
        val page = SystemPage(SelfProtectionPolicy.SAMSUNG_ACCESSIBILITY, "OmniGuard Browser Watcher On", title = "OmniGuard Browser Watcher")
        assertEquals(GuardSurface.ACCESSIBILITY, SelfProtectionPolicy.surfaceOf(page, own, SystemTerms(), HeldAccess()))
        assertTrue(page.packageName in SelfProtectionPolicy.WATCHED)
    }

    @Test
    fun xiaomiPagesAreRecognised() {
        val own = OwnLabels("OmniGuard Shared", "Watcher", "Media")
        val info = SystemPage("com.miui.securitycenter", "OmniGuard Shared", activityClass = "com.miui.appmanager.ApplicationsDetailsActivity")
        assertEquals(GuardSurface.APP_INFO, SelfProtectionPolicy.surfaceOf(info, own, SystemTerms(), HeldAccess()))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.miui.packageinstaller", "OmniGuard Uninstall"))
    }
}

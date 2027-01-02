package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowUsageStatsManager

/** An app that hangs: whoever asks for its window waits. */
@Implements(AccessibilityWindowInfo::class)
class HangingWindow : org.robolectric.shadows.ShadowAccessibilityWindowInfo() {
    @Implementation
    override fun getRoot(): AccessibilityNodeInfo? {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) readOnMain = true
        isAsked.countDown()
        mayAnswer.await(10, TimeUnit.SECONDS)
        return super.getRoot()
    }

    companion object {
        var isAsked = CountDownLatch(1)
        var mayAnswer = CountDownLatch(1)

        @Volatile
        var readOnMain = false
    }
}

/** Robolectric does not search by id. Android does that in the other app. */
@Implements(AccessibilityNodeInfo::class)
class SearchableNode : org.robolectric.shadows.ShadowAccessibilityNodeInfo() {
    @org.robolectric.annotation.RealObject private lateinit var node: AccessibilityNodeInfo

    @Implementation
    protected fun findAccessibilityNodeInfosByViewId(id: String): List<AccessibilityNodeInfo> = search(node, id)

    private fun search(from: AccessibilityNodeInfo, id: String): List<AccessibilityNodeInfo> =
        listOf(from).filter { it.viewIdResourceName == id } + (0 until from.childCount).flatMap { search(from.getChild(it), id) }
}

/** What is left for somebody who taps faster than the guard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FastTapDefenseTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val asked = mutableListOf<String?>()
    private val originalStarter = BlockerLauncher.starter
    private val settings = SelfProtectionPolicy.SETTINGS
    private val launcher = "com.motorola.launcher3"
    private val youtube = "com.google.android.youtube"
    private val adminPage = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val label get() = context.applicationInfo.loadLabel(context.packageManager).toString()
    private lateinit var service: UrlBarGamingWatcherService

    private val home = AccessibilityService.GLOBAL_ACTION_HOME
    private val back = AccessibilityService.GLOBAL_ACTION_BACK
    private val lock = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
    private val actions get() = shadowOf(service).globalActionsPerformed
    private val shield: android.view.View?
        get() = UrlBarGamingWatcherService::class.java.getDeclaredField("accessibilityShieldView")
            .apply { isAccessible = true }.get(service) as android.view.View?

    @Before
    fun setUp() {
        BlockerLauncher.starter = { _: Context, intent: Intent -> asked += intent.getStringExtra(LockedAppActivity.EXTRA_GUARD_SURFACE) }
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, service)
        SelfProtection.setEnabled(context, true)
        shadowOf(dpm).setActiveAdmin(SelfProtection.adminComponent(context))
    }

    @After
    fun tearDown() {
        HangingWindow.mayAnswer.countDown()
        BlockerLauncher.starter = originalStarter
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = false
        UrlBarGamingWatcher.onServiceStopped()
        service.onDestroy()
    }

    private fun node(pkg: String, text: String, id: String? = null, bounds: Rect? = null, vararg children: AccessibilityNodeInfo) =
        AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            this.text = text
            viewIdResourceName = id
            bounds?.let(::setBoundsInScreen)
            children.forEach { shadowOf(this).addChild(it) }
        }

    private fun show(vararg roots: AccessibilityNodeInfo) = shadowOf(service).setWindows(
        roots.map { root -> AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) } }
    )

    private fun show(pkg: String, text: String) = show(node(pkg, text))

    private fun event(type: Int, pkg: String, cls: String, vararg texts: String) = service.onAccessibilityEvent(
        AccessibilityEvent.obtain(type).apply { packageName = pkg; className = cls; text += texts }
    )

    private fun announce(pkg: String, cls: String) = event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, pkg, cls)

    private fun pass(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun openAdminPage() {
        show(settings, "$label Deactivate")
        announce(settings, adminPage)
    }

    private fun openWifi() {
        show(settings, "Wi-Fi Internet")
        announce(settings, "com.android.settings.SubSettings")
    }

    private fun goHome() {
        show(launcher, "Home")
        announce(launcher, "com.android.launcher3.Launcher")
    }

    // 1. The time-out

    @Test
    fun afterOneAttempt_allOfSettingsIsClosedForAMinute() {
        openAdminPage()
        goHome()
        pass(3_000)
        asked.clear()
        openWifi()
        assertEquals(listOf<String?>(GuardSurface.TIME_OUT.name), asked)
        assertNotNull(shield)
        goHome()
        pass(60_000)
        asked.clear()
        openWifi()
        assertEquals("open again by itself", emptyList<String?>(), asked)
        assertFalse("an ordinary page is no attempt", lock in actions)
    }

    @Test
    fun theSecondAttempt_locksThePhone_onceAndNotForEver() {
        openAdminPage()
        pass(2_000)
        assertFalse("one visit is one attempt", lock in actions)
        goHome()
        pass(700)
        openAdminPage()
        assertEquals(1, actions.count { it == lock })
        // The page is still there after unlocking. That is no third attempt.
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        UrlBarGamingWatcherService.onScreenOff()
        pass(20_000)
        keyguard.setKeyguardLocked(false)
        UrlBarGamingWatcherService.onUnlocked()
        pass(2_000)
        assertEquals(1, actions.count { it == lock })
        assertNotNull(shield)
    }

    @Test
    fun theBreakGetsLonger_andEndsByItself() {
        assertFalse(TamperTimeout.onAttempt(0L))
        assertFalse(TamperTimeout.isActive(60_000L))
        assertFalse("long ago", TamperTimeout.onAttempt(100_000L))
        assertTrue(TamperTimeout.onAttempt(110_000L))
        assertTrue(TamperTimeout.isActive(110_000L + 5 * 60_000L - 1))
        assertTrue(TamperTimeout.onAttempt(120_000L))
        assertTrue(TamperTimeout.isActive(120_000L + 15 * 60_000L - 1))
        assertFalse(TamperTimeout.isActive(120_000L + 15 * 60_000L))
    }

    @Test
    fun theRightPinEndsTheBreak_andAWrongOneDoesNot() = runBlocking {
        val dao = AppDatabase.getInstance(context).lockDao()
        ParentCommandEngine.setLocalParentPin(context, "482913")
        TamperTimeout.onAttempt()
        suspend fun enter(pin: String) = TotpVerificationService.verifyWithPinOrTotp(
            context, dao, pin, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime(), action = "Test"
        )
        assertFalse(enter("111111").authorized)
        assertTrue(TamperTimeout.isActive())
        assertTrue(enter("482913").authorized)
        assertFalse(TamperTimeout.isActive())
    }

    // 2. The cover comes first

    @Test
    fun aTapThatLeadsToAProtectedPage_coversBeforeThePageIsThere() {
        show(settings, "Settings")
        event(AccessibilityEvent.TYPE_VIEW_CLICKED, settings, "android.widget.LinearLayout", label)
        assertNotNull(shield)
        pass(2_000)
        assertNull("nothing came", shield)
        event(AccessibilityEvent.TYPE_VIEW_CLICKED, settings, "android.widget.LinearLayout", "Display")
        assertNull(shield)
    }

    @Test
    fun theNameOfThePageIsEnoughToCoverIt_andAHarmlessPageIsUncovered() {
        show(node(settings, ""))
        announce(settings, adminPage)
        assertNotNull("nothing on it can be read yet", shield)
        assertEquals(emptyList<String?>(), asked)
        show(settings, "Find My Device Deactivate")
        pass(200)
        assertNull(shield)
        assertFalse(TamperTimeout.isActive())
    }

    @Test
    fun androidsOwnWindowReport_isEnough() {
        show(settings, "$label Force stop Uninstall")
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
        assertEquals(listOf<String?>(GuardSurface.APP_INFO.name), asked)
        assertTrue("typeWindowsChanged" in java.io.File("src/main/res/xml/url_bar_watcher_config.xml").readText())
    }

    // 3. The pinned cover

    @Test
    fun theCoverStays_untilTheHomeScreenOrThePinPageIsSeen() {
        openAdminPage()
        shadowOf(service).setWindows(emptyList())
        pass(4_000)
        assertNotNull("nothing proves that the page is gone", shield)
        goHome()
        pass(200)
        assertNull(shield)
    }

    @Test
    fun theCoverDoesNotStayForEver() {
        openAdminPage()
        shadowOf(service).setWindows(emptyList())
        pass(9_000)
        assertNull(shield)
    }

    @Test
    fun thePinPageUncovers_onlyAfterItWasDrawn() {
        openAdminPage()
        BlockerLauncher.onLockScreenVisible(true)
        assertNotNull("touches still go through the opening page", shield)
        BlockerLauncher.onLockScreenDrawn()
        assertNull(shield)
        pass(500)
    }

    // 4. Reading never holds up the main thread

    @Test
    @Config(shadows = [HangingWindow::class])
    fun whileAnAppHangs_theWarningIsStillAnsweredAtOnce() {
        UrlBarGamingWatcherService.readsAtOnce = false
        HangingWindow.isAsked = CountDownLatch(1)
        HangingWindow.mayAnswer = CountDownLatch(1)
        HangingWindow.readOnMain = false
        show(settings, "$label Deactivate")
        announce(settings, adminPage)
        assertTrue(HangingWindow.isAsked.await(5, TimeUnit.SECONDS))
        val answer = OmniDeviceAdminReceiver().onDisableRequested(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED))
        assertEquals(SelfProtectionPolicy.ADMIN_WARNING, answer)
        assertTrue(lock in actions)
        pass(3_000)
        assertNotNull("covered as long as nothing is known", shield)
        HangingWindow.mayAnswer.countDown()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (home !in actions && System.nanoTime() < deadline) {
            Thread.sleep(10)
            pass(20)
        }
        assertTrue(home in actions)
        assertFalse(HangingWindow.readOnMain)
    }

    // 5. Cancelled while the phone is being locked, and covered first after unlocking

    @Test
    fun theOkDialogIsClosed_alsoWhenTheScreenDoesNotGoOff() {
        OmniDeviceAdminReceiver().onDisableRequested(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED))
        show(settings, "${SelfProtectionPolicy.ADMIN_WARNING} Cancel OK")
        pass(100)
        assertTrue(home in actions)
    }

    @Test
    fun afterUnlocking_theCoverIsThereBeforeThePageIs() {
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        OmniDeviceAdminReceiver().onDisableRequested(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED))
        keyguard.setKeyguardLocked(true)
        UrlBarGamingWatcherService.onScreenOff()
        shadowOf(service).setWindows(emptyList())
        pass(5_000)
        assertNull(shield)
        keyguard.setKeyguardLocked(false)
        UrlBarGamingWatcherService.onUnlocked()
        pass(100)
        assertNotNull(shield)
        goHome()
        pass(1_000)
        assertNull(shield)
    }

    // 6. Device admin and the accessibility service watch each other

    private fun switchWatcher(on: Boolean) = Settings.Secure.putString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        if (on) "${context.packageName}/${UrlBarGamingWatcherService::class.java.name}" else ""
    )

    private fun openedLast(pkg: String, cls: String) = shadowOf(context.getSystemService(android.app.usage.UsageStatsManager::class.java)).addEvent(
        ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass(cls).setTimeStamp(System.currentTimeMillis())
            .setEventType(android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED).build()
    )

    /** Android leaves out what happened in this very millisecond. The next look finds it. */
    private fun look() {
        Thread.sleep(3)
        LockdownWatch.check(context)
    }

    @Test
    @Config(shadows = [LockingPolicyManager::class])
    fun turningTheServiceOff_locksThePhone_andClosesSettingsWithoutIt() {
        LockingPolicyManager.locks = 0
        UrlBarGamingWatcher.onServiceStarted()
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
        switchWatcher(on = false)
        service.onUnbind(null)
        assertEquals(1, LockingPolicyManager.locks)
        assertTrue(SelfProtection.isLockedDown(context))

        openedLast("com.example.chat", "com.example.chat.Main")
        look()
        assertEquals(emptyList<String?>(), asked)
        openedLast(settings, "com.android.settings.password.ConfirmDeviceCredentialActivity")
        look()
        assertEquals("the screen lock is left alone", emptyList<String?>(), asked)
        openedLast(settings, "com.android.settings.Settings")
        look()
        assertEquals(listOf<String?>(GuardSurface.LOCKDOWN.name), asked)

        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        OwnerWindow.returnTo(activity, GuardSurface.LOCKDOWN)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        UrlBarGamingWatcher.onServiceStarted()
        AccessibilityKeeper.onServiceStarted(context)
        assertFalse(SelfProtection.isLockedDown(context))
    }

    @Test
    @Config(shadows = [LockingPolicyManager::class])
    fun aRestartByAndroid_andTheOwnersOwnSwitch_lockNothing() {
        LockingPolicyManager.locks = 0
        UrlBarGamingWatcher.onServiceStarted()
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
        switchWatcher(on = true)
        service.onUnbind(null)
        assertFalse(SelfProtection.isLockedDown(context))
        switchWatcher(on = false)
        OwnerWindow.open(endsOnLeave = true)
        service.onUnbind(null)
        OwnerWindow.close()
        assertEquals(0, LockingPolicyManager.locks)
        assertFalse(SelfProtection.isLockedDown(context))
    }

    // 7. Shorts

    private val screen = Rect(0, 0, 720, 1600)

    private fun openShort(height: Int = 1500) {
        show(node(youtube, "", bounds = screen, children = arrayOf(
            node(youtube, "", id = "$youtube:id/reel_recycler", bounds = Rect(0, 0, 720, height))
        )))
        announce(youtube, "com.google.android.apps.youtube.app.WatchWhileActivity")
    }

    private fun leaveShort() {
        show(node(youtube, "Home", bounds = screen))
        pass(1_000)
    }

    @Test
    @Config(shadows = [SearchableNode::class])
    fun aShortIsCovered_andBackIsRepeatedUntilItIsGone() {
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = true
        openShort()
        assertNotNull(shield)
        assertEquals(listOf(back), actions)
        pass(3_000)
        assertEquals(3, actions.count { it == back })
        assertTrue("Back did not help", home in actions)
        leaveShort()
        assertNull(shield)
        val after = actions.size
        pass(5_000)
        assertEquals(after, actions.size)
    }

    @Test
    @Config(shadows = [SearchableNode::class])
    fun aRowOfShortsOnTheStartPage_isNotAShort() {
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = true
        openShort(height = 500)
        assertNull(shield)
        assertEquals(emptyList<Int>(), actions)
    }

    @Test
    @Config(shadows = [SearchableNode::class])
    fun theThirdShortInAMinute_closesAllOfYoutubeForTwoMinutes() {
        UrlBarGamingWatcher.blockYoutubeShortsEnabled = true
        repeat(3) {
            openShort()
            leaveShort()
        }
        assertTrue(ShortsBreak.isActive())
        goHome()
        pass(1_000)
        val homes = actions.count { it == home }
        show(node(youtube, "A long video", bounds = screen))
        announce(youtube, "com.google.android.apps.youtube.app.WatchWhileActivity")
        assertNotNull(shield)
        assertTrue(actions.count { it == home } > homes)
        goHome()
        pass(ShortsBreak.BREAK_MS)
        show(node(youtube, "A long video", bounds = screen))
        announce(youtube, "com.google.android.apps.youtube.app.WatchWhileActivity")
        assertNull(shield)
    }

    // The switch for all of Settings

    @Test
    fun allOfSettingsNeedsThePin_onlyWhenTheOwnerChoseIt() {
        openWifi()
        assertEquals(emptyList<String?>(), asked)
        SelfProtection.setSettingsNeedPin(context, true)
        openWifi()
        assertEquals(listOf<String?>(GuardSurface.SETTINGS_PIN.name), asked)
        assertFalse("looking at Wi-Fi is no attempt", TamperTimeout.isActive())

        OwnerWindow.open(endsOnLeave = true)
        asked.clear()
        openWifi()
        pass(5 * 60_000L)
        openWifi()
        assertEquals("open for the whole visit", emptyList<String?>(), asked)
        show(settings, "$label Force stop Uninstall")
        announce(settings, "com.android.settings.SubSettings")
        assertEquals("but not our own pages", listOf<String?>(GuardSurface.APP_INFO.name), asked)
        TamperTimeout.clear()
        goHome()
        pass(3_000)
        asked.clear()
        openWifi()
        assertEquals(listOf<String?>(GuardSurface.SETTINGS_PIN.name), asked)
    }
}

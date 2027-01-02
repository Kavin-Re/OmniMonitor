package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.shadows.ShadowDevicePolicyManager
import java.time.Duration

@Implements(DevicePolicyManager::class)
class LockingPolicyManager : ShadowDevicePolicyManager() {
    @Implementation
    override fun lockNow() {
        locks++
    }

    companion object {
        var locks = 0
    }
}

/** Fast taps on the page that turns device admin off, as they were tried on a real phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DeviceAdminDefenseTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val asked = mutableListOf<String?>()
    private val originalStarter = BlockerLauncher.starter
    private val settings = SelfProtectionPolicy.SETTINGS
    private val adminPage = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"
    private val launcher = "com.motorola.launcher3"
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = SelfProtection.adminComponent(context)
    private val label get() = context.applicationInfo.loadLabel(context.packageManager).toString()
    private lateinit var service: UrlBarGamingWatcherService
    private var clicks = 0

    private val home = AccessibilityService.GLOBAL_ACTION_HOME
    private val lock = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
    private val actions get() = shadowOf(service).globalActionsPerformed
    private val shield: Any?
        get() = UrlBarGamingWatcherService::class.java.getDeclaredField("accessibilityShieldView").apply { isAccessible = true }.get(service)

    @Before
    fun setUp() {
        BlockerLauncher.starter = { _: Context, intent: Intent -> asked += intent.getStringExtra(LockedAppActivity.EXTRA_GUARD_SURFACE) }
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, service)
        SelfProtection.setEnabled(context, true)
        shadowOf(dpm).setActiveAdmin(admin)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        service.onDestroy()
    }

    private fun show(pkg: String, text: String, buttonId: String? = null) {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = pkg; this.text = text }
        if (buttonId != null) {
            val button = AccessibilityNodeInfo.obtain().apply { packageName = pkg; viewIdResourceName = buttonId; isClickable = true }
            shadowOf(button).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_CLICK) clicks++
                true
            }
            shadowOf(root).addChild(button)
        }
        shadowOf(service).setWindows(listOf(AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) }))
    }

    private fun announce(pkg: String, cls: String) = service.onAccessibilityEvent(
        AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = pkg; className = cls }
    )

    private fun pass(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun openAdminPage() {
        show(settings, "$label Deactivate")
        announce(settings, adminPage)
    }

    private fun goHome() {
        show(launcher, "Home")
        announce(launcher, "com.android.launcher3.Launcher")
    }

    @Test
    fun comingBackFromTheRecentApps_closesThePageAgainAtOnce() {
        openAdminPage()
        goHome()
        pass(200)
        val before = actions.count { it == home }
        openAdminPage()
        assertTrue("closed without a pause", actions.count { it == home } > before)
        assertNotNull(shield)
    }

    @Test
    fun aPageThatComesBackWithoutAnyEvent_isStillClosed() {
        openAdminPage()
        goHome()
        pass(300)
        val before = actions.count { it == home }
        show(settings, "$label Deactivate")
        pass(200)
        assertTrue(actions.count { it == home } > before)
    }

    @Test
    fun homeIsRepeated_untilThePageIsGone_andThenItStops() {
        openAdminPage()
        pass(1_000)
        assertTrue("$actions", actions.count { it == home } in 3..5)
        assertNotNull(shield)
        goHome()
        pass(2_000)
        assertNull("the cover ends with the page", shield)
        val after = actions.size
        pass(5_000)
        assertEquals(after, actions.size)
    }

    @Test
    fun cancelOnThePageIsPressed_andHomeFollowsWhenItIsGone() {
        show(settings, "$label Deactivate", "com.android.settings:id/cancel_button")
        announce(settings, adminPage)
        assertEquals(1, clicks)
        assertNotNull("covered before anything else can be tapped", shield)
        show(settings, "Apps")
        pass(100)
        assertTrue(home in actions)
    }

    @Test
    fun theOkDialogAfterDeactivate_isCancelled() {
        // It shows neither the app's name nor "Deactivate", only the answer of the receiver.
        show(settings, "${SelfProtectionPolicy.ADMIN_WARNING} Cancel OK", "android:id/button2")
        announce(settings, "androidx.appcompat.app.AlertDialog")
        assertEquals(1, clicks)
        assertNotNull(shield)
        pass(1_000)
        assertTrue("a Cancel that does nothing does not hold it up", home in actions)
    }

    @Test
    fun deactivateAndUninstall_isLeftAtOnce() {
        show(settings, "$label Deactivate & uninstall Uninstall app")
        announce(settings, adminPage)
        assertTrue(home in actions)
        assertNotNull(shield)
    }

    @Test
    fun theListOfAdminApps_asksForThePin() {
        show(settings, "Find My Device $label")
        announce(settings, "com.android.settings.Settings\$DeviceAdminSettingsActivity")
        assertEquals(listOf<String?>(GuardSurface.ADMIN_LIST.name), asked)
        assertNotNull(shield)
        OwnerWindow.returnTo(Robolectric.buildActivity(android.app.Activity::class.java).create().get(), GuardSurface.ADMIN_LIST)
    }

    @Test
    fun tappingDeactivate_locksThePhone_andThePageIsClosedAfterUnlocking() {
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val answer = OmniDeviceAdminReceiver().onDisableRequested(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED))
        assertEquals(SelfProtectionPolicy.ADMIN_WARNING, answer)
        assertEquals(listOf(lock), actions)
        assertNotNull("covered until the screen is off", shield)
        keyguard.setKeyguardLocked(true)
        UrlBarGamingWatcherService.onScreenOff()
        pass(50)
        assertNull("the cover must not lie above the lock screen", shield)

        show(settings, "${SelfProtectionPolicy.ADMIN_WARNING} Cancel OK", "android:id/button2")
        pass(5_000)
        assertEquals("nothing happens while it is locked", 0, clicks)
        keyguard.setKeyguardLocked(false)
        UrlBarGamingWatcherService.onUnlocked()
        pass(20)
        assertEquals(1, clicks)
    }

    @Test
    @Config(shadows = [LockingPolicyManager::class])
    fun withoutTheWatcher_deactivateLocksThroughDeviceAdmin() {
        LockingPolicyManager.locks = 0
        OmniDeviceAdminReceiver.lockPhone = { false }
        OmniDeviceAdminReceiver().onDisableRequested(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED))
        assertEquals(1, LockingPolicyManager.locks)
    }

    private fun loseAdmin() {
        while (dpm.isAdminActive(admin)) dpm.removeActiveAdmin(admin)
        OmniDeviceAdminReceiver().onDisabled(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLED))
        pass(50)
    }

    @Test
    fun afterAdminIsLost_everySettingsPageAsksForThePin_untilItIsOnAgain() {
        loseAdmin()
        assertTrue(SelfProtection.isLockedDown(context))
        show(settings, "Network & internet Battery")
        announce(settings, "com.android.settings.homepage.SettingsHomepageActivity")
        assertEquals(listOf<String?>(GuardSurface.LOCKDOWN.name), asked)

        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        OwnerWindow.returnTo(activity, GuardSurface.LOCKDOWN)
        assertEquals(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN, shadowOf(activity).nextStartedActivity.action)
        asked.clear()
        show(settings, "$label Activate this device admin app")
        announce(settings, adminPage)
        assertEquals("the parent is let through", emptyList<String?>(), asked)

        shadowOf(dpm).setActiveAdmin(admin)
        OmniDeviceAdminReceiver().onEnabled(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED))
        assertFalse(SelfProtection.isLockedDown(context))
        OwnerWindow.close()
        show(settings, "Network & internet Battery")
        announce(settings, "com.android.settings.homepage.SettingsHomepageActivity")
        assertEquals(emptyList<String?>(), asked)
    }

    @Test
    fun aSettingsPageThatIsOpenWhenAdminIsLost_isCoveredWithoutAnEvent() {
        show(settings, "Apps")
        loseAdmin()
        pass(100)
        assertEquals(listOf<String?>(GuardSurface.LOCKDOWN.name), asked)
    }

    @Test
    fun lockdown_leavesOtherAppsAndTheScreenLockAlone() {
        loseAdmin()
        show(launcher, "Home")
        pass(2_000)
        for ((pkg, cls) in listOf(
            settings to "com.android.settings.FallbackHome",
            settings to "com.android.settings.password.ConfirmDeviceCredentialActivity",
            "com.google.android.permissioncontroller" to "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity",
            context.packageName to LockedAppActivity::class.java.name,
            "com.example.chat" to "com.example.chat.Main"
        )) {
            show(pkg, "Something")
            announce(pkg, cls)
            assertEquals(cls, emptyList<String?>(), asked)
            assertNull(cls, shield)
        }
    }

    @Test
    fun theOwnersOwnRemoval_isNotALockdown_andTurningProtectionOffEndsOne() {
        OwnerWindow.open(endsOnLeave = true)
        loseAdmin()
        assertFalse(SelfProtection.isLockedDown(context))
        OwnerWindow.close()
        loseAdmin()
        assertTrue(SelfProtection.isLockedDown(context))
        SelfProtection.setEnabled(context, false)
        SelfProtection.setEnabled(context, true)
        assertFalse(SelfProtection.isLockedDown(context))
    }

    @Test
    fun theServiceIsToldOfNewWindowsWithoutDelay() {
        val xml = java.io.File("src/main/res/xml/url_bar_watcher_config.xml").readText()
        assertTrue("android:notificationTimeout=\"0\"" in xml)
    }
}

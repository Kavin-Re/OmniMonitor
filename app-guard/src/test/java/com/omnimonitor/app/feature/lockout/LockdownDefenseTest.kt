package com.omnimonitor.app.feature.lockout

import android.app.KeyguardManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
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
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowUsageStatsManager

/**
 * The ways around v0.4.1 that were found on a real phone and in Android's source. Pages that Android 14 hides from us
 * are shown here as they are there: a window without content, and no event that names it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, shadows = [LockingPolicyManager::class])
class LockdownDefenseTest {
    @get:Rule val state = GuardStateRule()

    private val context: android.app.Application = ApplicationProvider.getApplicationContext()
    private val asked = mutableListOf<String?>()
    private val originalStarter = BlockerLauncher.starter
    private val settings = SelfProtectionPolicy.SETTINGS
    private val permissions = "com.google.android.permissioncontroller"
    private val quickPrivacy = "com.android.permissioncontroller.safetycenter.ui.SafetyCenterQsActivity"
    private val launcher = "com.motorola.launcher3"
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = SelfProtection.adminComponent(context)
    private val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
    private lateinit var service: UrlBarGamingWatcherService
    private val lockdown = GuardSurface.LOCKDOWN.name
    private val parentPage = GuardSurface.PARENT_PAGE.name

    private val shield: android.view.View?
        get() = UrlBarGamingWatcherService::class.java.getDeclaredField("accessibilityShieldView")
            .apply { isAccessible = true }.get(service) as android.view.View?

    @Before
    fun setUp() {
        LockingPolicyManager.locks = 0
        BlockerLauncher.starter = { _: Context, intent: Intent -> asked += intent.getStringExtra(LockedAppActivity.EXTRA_GUARD_SURFACE) }
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        setActive(service)
        SelfProtection.setEnabled(context, true)
        shadowOf(dpm).setActiveAdmin(admin)
        usageAccess(true)
        ShadowSettings.setCanDrawOverlays(true)
        switchWatcher(on = true)
        UrlBarGamingWatcher.onServiceStarted()
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        ShadowSettings.setCanDrawOverlays(false)
        UrlBarGamingWatcher.onServiceStopped()
        service.onDestroy()
    }

    private fun setActive(value: UrlBarGamingWatcherService?) =
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, value)

    private fun usageAccess(on: Boolean) = shadowOf(context.getSystemService(android.app.AppOpsManager::class.java)).setMode(
        android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName,
        if (on) android.app.AppOpsManager.MODE_ALLOWED else android.app.AppOpsManager.MODE_IGNORED
    )

    private fun switchWatcher(on: Boolean) = Settings.Secure.putString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        if (on) "${context.packageName}/${UrlBarGamingWatcherService::class.java.name}" else ""
    )

    private fun usage(type: Int, pkg: String, cls: String) {
        shadowOf(context.getSystemService(UsageStatsManager::class.java)).addEvent(
            ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass(cls)
                .setTimeStamp(System.currentTimeMillis()).setEventType(type).build()
        )
        Thread.sleep(3) // Android leaves out what happened in this very millisecond.
    }

    private fun opened(pkg: String, cls: String) = usage(UsageEvents.Event.ACTIVITY_RESUMED, pkg, cls)
    private fun left(pkg: String, cls: String) = usage(UsageEvents.Event.ACTIVITY_PAUSED, pkg, cls)
    private fun pass(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun window(pkg: String?, text: String = "") = AccessibilityWindowInfo.obtain().also { window ->
        shadowOf(window).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        pkg?.let { shadowOf(window).setRoot(AccessibilityNodeInfo.obtain().apply { packageName = it; this.text = text }) }
    }

    private fun windows(vararg shown: AccessibilityWindowInfo) {
        shadowOf(service).setWindows(shown.toList())
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }

    // Status & privacy, whose content Android hides

    @Test
    fun statusAndPrivacy_isClosedByItsName() {
        opened(permissions, quickPrivacy)
        windows(window(null))
        assertEquals(listOf<String?>(parentPage), asked)
        assertNotNull(shield)
        assertFalse("adults open it by accident", TamperTimeout.isActive())
        assertEquals(0, LockingPolicyManager.locks)
    }

    @Test
    fun aNameThatComesAfterTheWindow_isStillFound() {
        windows(window(null))
        assertEquals(emptyList<String?>(), asked)
        pass(700)
        opened(permissions, quickPrivacy)
        pass(150)
        assertEquals(listOf<String?>(parentPage), asked)
    }

    @Test
    fun theOtherHiddenPages_andOnlyThose() {
        val closed = listOf(
            permissions to "com.android.permissioncontroller.safetycenter.ui.SafetyCenterActivity",
            permissions to "com.android.permissioncontroller.permission.ui.ManagePermissionsActivity",
            permissions to "com.android.permissioncontroller.permission.ui.AppPermissionActivity",
            permissions to "com.android.permissioncontroller.permission.ui.ReviewAccessibilityServicesActivity",
            settings to "com.android.settings.privatespace.PrivateSpaceSetupActivity",
            settings to "com.android.settings.Settings\$UserSettingsActivity",
            SelfProtectionPolicy.SYSTEM_UI to "com.android.systemui.user.CreateUserActivity"
        )
        val open = listOf(
            permissions to "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity",
            permissions to "com.android.permissioncontroller.role.ui.RequestRoleActivity",
            "com.example.bank" to "com.example.bank.HiddenLogin"
        )
        for ((pkg, cls) in open + closed) {
            asked.clear()
            opened(pkg, cls)
            windows(window(null))
            pass(3_500)
            assertEquals(cls, (pkg to cls) in closed, parentPage in asked)
            left(pkg, cls)
            windows(window(launcher, "Home"))
            pass(6_000)
        }
    }

    @Test
    fun afterThePin_statusAndPrivacyStaysOpen_alsoOverTheHomeScreen() {
        OwnerWindow.open(endsOnLeave = true)
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        OwnerWindow.returnTo(activity, GuardSurface.PARENT_PAGE)
        OwnerWindow.onLeftForAnotherApp(android.os.SystemClock.elapsedRealtime() + 5_000)
        opened(permissions, quickPrivacy)
        windows(window(null))
        pass(1_000)
        assertEquals(emptyList<String?>(), asked)
        assertNull(shield)
    }

    @Test
    fun aPageThatWasNeverReportedAsClosed_asksNobodyLater() {
        opened(permissions, quickPrivacy)
        val front = PagesInFront()
        assertEquals(1, front.look(context).size)
        left(permissions, quickPrivacy)
        usage(UsageEvents.Event.ACTIVITY_STOPPED, permissions, quickPrivacy)
        assertEquals(0, front.look(context).size)
        windows(window(launcher, "Home"))
        pass(1_000)
        assertEquals(emptyList<String?>(), asked)
    }

    // Lockdown without the accessibility service

    private val adminPage = SelfProtectionPolicy.DEVICE_ADMIN_PAGE

    private fun removeAccess() {
        switchWatcher(on = false)
        service.onUnbind(null)
        setActive(null)
        LockingPolicyManager.locks = 0
        asked.clear()
    }

    private fun lockAndUnlock() {
        keyguard.setKeyguardLocked(true)
        LockdownWatch.check(context)
        keyguard.setKeyguardLocked(false)
    }

    private fun later(ms: Long) = org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    @Test
    fun everyReturnToDeviceAdmin_locksAgain() {
        removeAccess()
        repeat(3) {
            opened(settings, adminPage)
            LockdownWatch.check(context)
            assertEquals(it + 1, LockingPolicyManager.locks)
            left(settings, adminPage)
            lockAndUnlock()
            opened(launcher, "Home")
            LockdownWatch.check(context)
            later(4_000)
            LockdownWatch.check(context)
            left(launcher, "Home")
        }
        assertEquals("the lock is the answer", emptyList<String?>(), asked)
    }

    @Test
    fun theSamePageAfterUnlocking_asksForThePin_andDoesNotLockForEver() {
        removeAccess()
        opened(settings, adminPage)
        LockdownWatch.check(context)
        left(settings, adminPage)
        lockAndUnlock()
        LockdownWatch.check(context)
        opened(settings, adminPage)
        later(3_500)
        LockdownWatch.check(context)
        assertEquals(1, LockingPolicyManager.locks)
        assertEquals(listOf<String?>(lockdown), asked)
    }

    @Test
    fun lockingEndsTheOldPageOfSettings() {
        removeAccess()
        opened(settings, adminPage)
        LockdownWatch.check(context)
        val started = generateSequence { shadowOf(context).nextStartedActivity }.first { it.component?.className == adminPage }
        val both = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        assertEquals(both, started.flags and both)
    }

    @Test
    fun unlockingDuringLockdown_opensThePinPage_andOtherwiseNothing() {
        LockdownWatch.onUnlocked(context)
        assertEquals(emptyList<String?>(), asked)
        removeAccess()
        LockdownWatch.onUnlocked(context)
        assertEquals(listOf<String?>(lockdown), asked)
    }

    @Test
    fun settingsInSplitScreen_isSeenBesideTheOtherApp() {
        removeAccess()
        opened(settings, "com.android.settings.Settings")
        opened("com.example.racer", "com.example.racer.Main")
        LockdownWatch.check(context)
        assertEquals(listOf<String?>(lockdown), asked)
        LockdownWatch.check(context)
        assertEquals("not ten times a second", 1, asked.size)
        later(1_100)
        LockdownWatch.check(context)
        assertEquals(2, asked.size)
        val home = generateSequence { shadowOf(context).nextStartedActivity }.any { Intent.CATEGORY_HOME in it.categories.orEmpty() }
        assertTrue("Home ends the split screen", home)
        repeat(5) {
            later(1_100)
            LockdownWatch.check(context)
        }
        assertEquals(3, asked.size)
    }

    @Test
    fun theUninstallQuestion_isClosedWithoutService_andAlsoWithoutDeviceAdmin() {
        removeAccess()
        val installer = "com.google.android.packageinstaller"
        val question = "com.android.packageinstaller.UninstallerActivity"
        opened(installer, question)
        LockdownWatch.check(context)
        assertEquals(1, LockingPolicyManager.locks)
        left(installer, question)
        while (dpm.isAdminActive(admin)) dpm.removeActiveAdmin(admin)
        later(4_000)
        LockdownWatch.check(context)
        opened(installer, question)
        LockdownWatch.check(context)
        assertEquals(listOf<String?>(lockdown), asked)
    }

    @Test
    fun theWatch_runsOnlyDuringLockdown() {
        assertFalse(LockdownWatch.isNeeded(context))
        removeAccess()
        assertTrue(LockdownWatch.isNeeded(context))
        OwnerWindow.open(endsOnLeave = true)
        assertFalse(LockdownWatch.isNeeded(context))
    }

    // What was taken away without the PIN

    @Test
    fun resettingAppPreferences_startsLockdown_untilAllIsBack() {
        OmniDeviceAdminReceiver.lockPhone = { false }
        assertFalse(GuardAccess.check(context))
        usageAccess(false)
        ShadowSettings.setCanDrawOverlays(false)
        assertTrue(GuardAccess.check(context))
        assertFalse("once", GuardAccess.check(context))
        assertEquals(1, LockingPolicyManager.locks)
        assertTrue(SelfProtection.isLockedDown(context))

        // Nothing has a name now. The hidden page that turns the service off is closed all the same.
        windows(window(null))
        assertEquals(listOf<String?>(lockdown), asked)

        OwnerWindow.open(endsOnLeave = true)
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        OwnerWindow.returnTo(activity, GuardSurface.LOCKDOWN)
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        usageAccess(true)
        OwnerWindow.returnTo(activity, GuardSurface.LOCKDOWN)
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(activity).nextStartedActivity.action)
        ShadowSettings.setCanDrawOverlays(true)
        assertFalse(GuardAccess.check(context))
        assertFalse(SelfProtection.isLockedDown(context))
    }

    @Test
    fun theOwnerMayTakeAccessAway() {
        GuardAccess.check(context)
        OwnerWindow.open(endsOnLeave = true)
        usageAccess(false)
        assertFalse(GuardAccess.check(context))
        OwnerWindow.close()
        assertFalse(GuardAccess.check(context))
        assertFalse(SelfProtection.isLockedDown(context))
        assertEquals(0, LockingPolicyManager.locks)
    }

    @Test
    fun accessThatWasNeverGiven_isNotLost() {
        context.getSharedPreferences("omni_self_protection", Context.MODE_PRIVATE).edit().clear().commit()
        SelfProtection.setEnabled(context, true)
        usageAccess(false)
        ShadowSettings.setCanDrawOverlays(false)
        assertFalse(GuardAccess.check(context))
        assertFalse(SelfProtection.isLockedDown(context))
    }

    @Test
    fun aServiceSwitchedOffWhileTheAppWasNotRunning_isNoticedAtTheNextStart() {
        UrlBarGamingWatcher.onServiceStopped()
        setActive(null)
        assertFalse("Android may still be starting it", AccessibilityKeeper.noticeIfSwitchedOff(context))
        switchWatcher(on = false)
        assertTrue(AccessibilityKeeper.noticeIfSwitchedOff(context))
        assertFalse("once", AccessibilityKeeper.noticeIfSwitchedOff(context))
        assertEquals(1, LockingPolicyManager.locks)
        assertTrue(SelfProtection.isLockedDown(context))
    }

    @Test
    fun theOwnersOwnSwitch_isNotNoticed() {
        OwnerWindow.open(endsOnLeave = true)
        switchWatcher(on = false)
        service.onUnbind(null)
        setActive(null)
        OwnerWindow.close()
        assertFalse(AccessibilityKeeper.noticeIfSwitchedOff(context))
        assertEquals(0, LockingPolicyManager.locks)
    }

    // Pages by their content

    private val own = OwnLabels("OmniGuard Shared", "OmniGuard Website Guard", "OmniGuard Media")
    private val words = mapOf(
        "reset_app_preferences" to "Reset app preferences",
        "reset_app_preferences_title" to "Reset app preferences?",
        "notification_app_switch_label" to "All %1\$s notifications",
        "user_settings_title" to "Users",
        "private_space_title" to "Private space"
    )
    private val terms = SystemTermsReader { _, name -> words[name] }.termsFor(settings, own.accessibilityService, own.app)
    private val sub = "com.android.settings.SubSettings"

    private fun surface(text: String, title: String = "", cls: String = sub, pkg: String = settings, held: HeldAccess = HeldAccess(admin = true, notifications = true)) =
        SelfProtectionPolicy.surfaceOf(SystemPage(pkg, text, title, cls), own, terms, held)

    @Test
    fun theNewPagesOfSettings() {
        val question = "Reset app preferences? This will reset all preferences for: Disabled apps Cancel Reset apps"
        assertEquals(GuardSurface.RESET_APPS, surface(question, cls = "android.app.AlertDialog"))
        assertNull("the list before it", surface("Reset app preferences Erase all data (factory reset)", "Reset options"))
        assertTrue(SelfProtectionPolicy.leadsToProtectedPage(listOf("Reset app preferences"), own, terms))

        assertEquals(GuardSurface.SPECIAL_ACCESS, surface("OmniGuard Shared All OmniGuard Shared notifications Monitor", "OmniGuard Shared"))
        assertEquals(
            GuardSurface.SPECIAL_ACCESS,
            surface("OmniGuard Shared Monitor", cls = "com.android.settings.Settings\$AppNotificationSettingsActivity")
        )
        assertNull("another app", surface("All Chrome notifications", "Chrome"))
        assertNull("a list", surface("All apps Chrome OmniGuard Shared", "App notifications"))
        assertNull(
            "turning them on is allowed",
            surface("OmniGuard Shared All OmniGuard Shared notifications", held = HeldAccess(admin = true))
        )

        assertEquals(GuardSurface.PARENT_PAGE, surface("Allow user switch Add user", "Users"))
        assertEquals(GuardSurface.PARENT_PAGE, surface("Delete space", "Private space"))
        assertNull("a Device Owner forbids users itself", surface("Add user", "Users", held = HeldAccess(deviceOwner = true)))
        assertNull("the row that leads there", surface("Users Backup Reset options", "System"))
    }

    @Test
    fun aDeviceAdminThatIsRemovedWithoutThePin_stillStartsLockdown() {
        while (dpm.isAdminActive(admin)) dpm.removeActiveAdmin(admin)
        OmniDeviceAdminReceiver().onDisabled(context, Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLED))
        assertTrue(SelfProtection.isLockedDown(context))
    }
}

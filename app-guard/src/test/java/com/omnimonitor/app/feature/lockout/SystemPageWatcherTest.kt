package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.time.Duration

/** The real service with real events: from a page on screen to the owner check in front of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SystemPageWatcherTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val shown = mutableListOf<String?>()
    private val originalStarter = BlockerLauncher.starter
    private val settings = SelfProtectionPolicy.SETTINGS
    private lateinit var service: UrlBarGamingWatcherService
    private val label get() = context.applicationInfo.loadLabel(context.packageManager).toString()

    @Before
    fun setUp() {
        BlockerLauncher.starter = { _: Context, intent: Intent -> shown += intent.getStringExtra(LockedAppActivity.EXTRA_GUARD_SURFACE) }
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, service)
        SelfProtection.setEnabled(context, true)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = originalStarter
        service.onDestroy()
    }

    private fun window(pkg: String, text: String): AccessibilityWindowInfo {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = pkg; this.text = text }
        return AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) }
    }

    private fun open(pkg: String, text: String, cls: String = "$pkg.SubSettings", type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        shadowOf(service).setWindows(listOf(window(pkg, text)))
        service.onAccessibilityEvent(AccessibilityEvent.obtain(type).apply { packageName = pkg; className = cls })
    }

    @Test
    fun ownAppInfo_opensTheOwnerCheck_andOtherAppsDoNot() {
        open(settings, "Chess Force stop Uninstall")
        assertEquals(emptyList<String?>(), shown)
        open(settings, "$label Force stop Uninstall")
        assertEquals(listOf<String?>(GuardSurface.APP_INFO.name), shown)
    }

    @Test
    fun uninstallDialog_opensTheOwnerCheck() {
        open("com.google.android.packageinstaller", "$label Do you want to uninstall this app?", "android.app.AlertDialog")
        assertEquals(listOf<String?>(GuardSurface.UNINSTALL.name), shown)
    }

    @Test
    fun withProtectionOff_nothingIsClosed() {
        SelfProtection.setEnabled(context, false)
        open(settings, "$label Force stop Uninstall")
        assertEquals(emptyList<String?>(), shown)
    }

    @Test
    fun ownerWindow_letsTheOwnerIn_untilAnotherAppOpens() {
        OwnerWindow.open(endsOnLeave = true)
        open(settings, "$label Force stop Uninstall")
        open("com.android.systemui", "Shade", "android.widget.FrameLayout")
        open(settings, "$label Force stop Uninstall")
        assertEquals(emptyList<String?>(), shown)
        open("com.motorola.launcher3", "Home", "com.android.launcher3.Launcher")
        open(settings, "$label Force stop Uninstall")
        assertEquals(listOf<String?>(GuardSurface.APP_INFO.name), shown)
    }

    @Test
    fun wordsOfTwoWindows_areNotMixed() {
        shadowOf(service).setWindows(listOf(window(settings, "Chess Force stop"), window("com.example.chat", label)))
        service.onAccessibilityEvent(
            AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply { packageName = settings; className = "x.SubSettings" }
        )
        assertEquals(emptyList<String?>(), shown)
    }

    @Test
    fun safeModeDialog_isDismissed() {
        val title = android.content.res.Resources.getSystem().let { it.getString(it.getIdentifier("reboot_safemode_title", "string", "android")) }
        open("android", title, "android.app.AlertDialog")
        assertTrue(AccessibilityService.GLOBAL_ACTION_BACK in shadowOf(service).globalActionsPerformed)
        assertEquals(emptyList<String?>(), shown)
    }

    @Test
    fun aPageStaysOpen_whenItsSwitchWasJustTurnedOnThere() {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val page = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"
        open(settings, "$label Activate", page)
        shadowOf(dpm).setActiveAdmin(SelfProtection.adminComponent(context))
        open(settings, "$label Deactivate", page, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(emptyList<String?>(), shown)
        open("com.motorola.launcher3", "Home", "com.android.launcher3.Launcher")
        open(settings, "$label Deactivate", page)
        assertEquals(listOf<String?>(GuardSurface.DEVICE_ADMIN.name), shown)
    }

    @Test
    fun onAChildsPhone_ownUpdatesStayOpen_andOtherInstallerPagesDoNot() {
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        val installer = "com.google.android.packageinstaller"
        open(installer, "$label Do you want to update this app?", "com.android.packageinstaller.PackageInstallerActivity")
        assertEquals(emptyList<String?>(), shown)
        open(installer, "$label Do you want to uninstall this app?", "com.android.packageinstaller.UninstallerActivity")
        assertEquals(listOf<String?>(GuardSurface.UNINSTALL.name), shown)
    }
}

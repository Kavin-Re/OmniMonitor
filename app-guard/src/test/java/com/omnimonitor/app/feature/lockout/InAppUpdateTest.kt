package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.After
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

/**
 * The update from build 1002 to v0.4.0 was closed on a real phone. The texts, classes and view ids here were read from
 * com.google.android.packageinstaller and com.android.settings in Google's system images of Android 14 and 15.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class InAppUpdateTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val installer = "com.google.android.packageinstaller"
    private val ids = "com.android.packageinstaller:id"
    private val launcher = "com.motorola.launcher3"
    private val settings = SelfProtectionPolicy.SETTINGS
    private val alert = "android.app.AlertDialog"
    private val oldPage = "com.android.packageinstaller.PackageInstallerActivity"
    private val newPage = "com.android.packageinstaller.v2.ui.InstallLaunch"
    private val uninstaller = "com.android.packageinstaller.UninstallerActivity"
    private val label get() = context.applicationInfo.loadLabel(context.packageManager).toString()

    private val asked = mutableListOf<String?>()
    private val original = BlockerLauncher.starter
    private lateinit var service: UrlBarGamingWatcherService
    private var cancels = 0
    private val locks get() = shadowOf(service).globalActionsPerformed.count { it == AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN }

    private val english = mapOf(
        "install_confirm_question" to "Do you want to install this app?",
        "install_confirm_question_update" to "Do you want to update this app?",
        "install_confirm_question_update_owner_reminder" to
            "<p>Update this app from <b>%1\$s</b>?</p><p>This app normally receives updates from <b>%2\$s</b>. By updating from a " +
            "different source, you may receive future updates from any source on your phone. App functionality may change.</p>",
        "installing" to "Installing…", "install_done" to "App installed.", "install_failed" to "App not installed.",
        "uninstall_application_title" to "Uninstall app", "uninstall_application_text" to "Do you want to uninstall this app?",
        "uninstall_update_title" to "Uninstall update",
        "uninstall_application_text_current_user_clone_profile" to "Do you want to delete this app?",
        "uninstall_update_text" to "Replace this app with the factory version? All data will be removed."
    )
    private val hindi = mapOf(
        "install_confirm_question" to "क्या आपको यह ऐप्लिकेशन इंस्टॉल करना है?",
        "install_confirm_question_update" to "क्या आप इस ऐप्लिकेशन को अपडेट करना चाहते हैं?",
        "uninstall_application_title" to "ऐप्लिकेशन अनइंस्‍टॉल करें",
        "uninstall_application_text" to "क्‍या आपको इस ऐप्लिकेशन को अनइंस्‍टॉल करना है?"
    )

    @Before
    fun setUp() {
        BlockerLauncher.starter = { _: Context, i: Intent -> asked += i.getStringExtra(LockedAppActivity.EXTRA_GUARD_SURFACE) }
        service = Robolectric.buildService(UrlBarGamingWatcherService::class.java).create().get()
        service.stopBackgroundTicksForTest()
        UrlBarGamingWatcherService::class.java.getDeclaredField("activeInstance").apply { isAccessible = true }.set(null, service)
        SelfProtection.setEnabled(context, true)
    }

    @After
    fun tearDown() {
        BlockerLauncher.starter = original
        service.onDestroy()
    }

    private fun pass(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun show(pkg: String, text: String, cls: String, title: String = "", viewIds: List<String> = emptyList()) {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = pkg; this.text = text }
        fun child(id: String) = AccessibilityNodeInfo.obtain().apply { packageName = pkg; viewIdResourceName = id; isClickable = true }
        viewIds.forEach { shadowOf(root).addChild(child(it)) }
        if (pkg == installer) shadowOf(root).addChild(
            child("android:id/button2").also { button ->
                shadowOf(button).setOnPerformActionListener { action, _ -> if (action == AccessibilityNodeInfo.ACTION_CLICK) cancels++; true }
            }
        )
        shadowOf(service).setWindows(listOf(AccessibilityWindowInfo.obtain().also { shadowOf(it).setRoot(root) }))
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg; className = cls
            if (title.isNotEmpty()) this.text += title
        })
    }

    private fun goHome() = show(launcher, "Home", "com.android.launcher3.Launcher")

    private fun assertOpen(what: String) {
        assertEquals(what, emptyList<String?>(), asked)
        assertEquals("$what: Cancel was pressed", 0, cancels)
        assertFalse(what, TamperTimeout.isActive())
        assertEquals(what, 0, locks)
    }

    private fun installHelper(pkg: String, appFlags: Int = ApplicationInfo.FLAG_SYSTEM) =
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; flags = appFlags }
        })

    // ---- The policy, with and without the words of the installer

    private fun surface(
        text: String, cls: String = alert, host: String = "", words: Map<String, String> = emptyMap(), viewIds: Set<String> = emptySet()
    ) = SelfProtectionPolicy.surfaceOf(
        SystemPage(installer, text, "", cls, viewIds, host), OwnLabels("OmniGuard Shared", "S", "N"),
        SystemTermsReader { _, name -> words[name] }.termsFor(installer, ""), HeldAccess()
    )

    @Test
    fun everyStepOfAnUpdate_isRecognisedByItsWords() {
        for (words in listOf(english, hindi)) for (name in words.keys.filter { it.startsWith("install") }) {
            val shown = words.getValue(name).replace("<p>", "").replace("</p>", "\n").replace(Regex("</?b>"), "")
                .replace("%1\$s", "OmniGuard Shared").replace("%2\$s", "Files")
            assertNull("$name: $shown", surface("OmniGuard Shared $shown Cancel", words = words))
        }
        // Android 14 asks it in one line.
        assertNull(surface("OmniGuard Shared Update this app from Files? Cancel", words = mapOf("install_confirm_question_update_owner_reminder" to "Update this app from %1\$s?")))
    }

    @Test
    fun everyUninstallQuestion_isStillRecognised() {
        for (words in listOf(english, hindi)) for (name in words.keys.filter { it.startsWith("uninstall") }) {
            val shown = "OmniGuard Shared ${words.getValue(name)} Cancel OK"
            assertEquals(name, GuardSurface.UNINSTALL, surface(shown, words = words))
            assertEquals("$name after an install", GuardSurface.UNINSTALL, surface(shown, host = newPage, words = words))
        }
        assertEquals(GuardSurface.UNINSTALL, surface("OmniGuard Shared", host = uninstaller))
        assertEquals(GuardSurface.UNINSTALL, surface("OmniGuard Shared", host = "com.android.packageinstaller.v2.ui.UninstallLaunch"))
    }

    @Test
    fun withoutAnyWords_theViewIdsOrTheActivityBelowAreEnough() {
        for (id in listOf("install_confirm_question", "install_confirm_question_update", "install_success", "install_failed_conflict", "installing", "staging")) {
            assertNull(id, surface("OmniGuard Shared ?", viewIds = setOf("$ids/$id")))
        }
        for (host in listOf(oldPage, newPage, "com.android.packageinstaller.InstallInstalling", "com.android.packageinstaller.InstallSuccess")) {
            assertNull(host, surface("OmniGuard Shared ?", host = host))
        }
        assertEquals(GuardSurface.INSTALLER_PAGE, surface("OmniGuard Shared ?"))
        assertNull("another app", surface("Chess ?"))
        assertFalse(GuardSurface.INSTALLER_PAGE.isLeftAtOnce)
        assertFalse(GuardSurface.INSTALLER_PAGE.startsTimeOut)
    }

    // ---- Names of resources

    /** Google's installer: the app is called com.google.android…, and what is inside com.android… */
    private class GoogleInstaller(base: Resources, val inside: String) : Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getIdentifier(name: String?, defType: String?, defPackage: String?) =
            if (defPackage == inside && name == "install_confirm_question_update") 0x7f0a0001 else 0
        override fun getResourcePackageName(resid: Int) = if (resid ushr 24 == 0x7f) inside else "android"
        override fun getString(id: Int) = if (id == 0x7f0a0001) "Do you want to update this app?" else throw NotFoundException()
    }

    @Test
    fun aRenamedApp_isReadUnderTheNameOfItsResources() {
        val question = "install_confirm_question_update"
        fun read(app: ApplicationInfo, inside: String): String? {
            val resources = GoogleInstaller(context.resources, inside)
            return SystemStrings.find(resources, SystemStrings.resourcePackages(resources, app), question)
        }
        val info = ApplicationInfo().apply { packageName = installer; labelRes = 0x7f0a0002 }
        assertEquals(english[question], read(info, "com.android.packageinstaller"))
        // The name is known even when the app declares nothing of its own.
        assertEquals(english[question], read(ApplicationInfo().apply { packageName = installer; icon = 0x0108_0001 }, "com.android.packageinstaller"))
        assertEquals(english[question], read(ApplicationInfo().apply { packageName = "com.maker.settings"; theme = 0x7f140001 }, "com.android.settings"))
        assertNull(read(ApplicationInfo().apply { packageName = "com.maker.settings"; icon = 0x0108_0001 }, "com.android.settings"))
    }

    // ---- The service

    @Test
    fun theUpdate_staysOpenFromStartToEnd_onAndroid14And15() {
        for (page in listOf(oldPage, newPage)) {
            show(installer, "", page)
            show(installer, "$label Cancel Install", alert)
            pass(300)
            show(installer, "$label Do you want to update this app? Cancel Update", alert, viewIds = listOf("$ids/install_confirm_question_update"))
            pass(3_000)
            show("com.android.vending", "Scan app?", "com.google.android.finsky.protect.ConsentDialog")
            show(installer, "$label Installing… Cancel", alert, viewIds = listOf("$ids/installing"))
            pass(3_000)
            show(installer, "$label App installed. Done Open", alert, viewIds = listOf("$ids/install_success"))
            pass(3_000)
            assertOpen(page)
            goHome()
        }
    }

    @Test
    fun theQuestionAlone_isEnough_whenAndroidReportsNoActivity() {
        show(installer, "$label Cancel Install", alert)
        pass(400)
        show(installer, "$label Do you want to update this app? Cancel Update", alert, viewIds = listOf("$ids/install_confirm_question_update"))
        pass(5_000)
        assertOpen("question")
    }

    @Test
    fun anUnknownPage_asksForThePin_withoutCancel_breakOrLock() {
        repeat(3) {
            show(installer, "$label ?", alert)
            pass(1_000)
            assertEquals("still being read", it, asked.size)
            pass(900)
            goHome()
            pass(6_000)
        }
        assertEquals(List(3) { GuardSurface.INSTALLER_PAGE.name }, asked)
        assertEquals(0, cancels)
        assertEquals(0, locks)
        assertFalse(TamperTimeout.isActive())
    }

    @Test
    fun uninstall_isStillCancelledAtOnce() {
        show(installer, "", uninstaller)
        show(installer, "$label Do you want to uninstall this app? Cancel OK", alert)
        pass(900)
        assertTrue(cancels > 0)
        assertEquals(GuardSurface.UNINSTALL.name, asked.first())
        assertTrue(TamperTimeout.isActive())
    }

    @Test
    fun anOldInstall_doesNotExcuseWhatComesLater() {
        show(installer, "$label Do you want to update this app?", oldPage)
        goHome()
        show(installer, "$label ?", alert)
        pass(2_000)
        assertEquals(listOf<String?>(GuardSurface.INSTALLER_PAGE.name), asked)
    }

    @Test
    fun onAChildsPhone_otherAppsOfThisProjectUpdateToo_andTheirRemovalIsClosed() {
        SelfProtection.setEnabled(context, false)
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        show(installer, "", oldPage)
        show(installer, "OmniMonitor Do you want to update this app? Cancel Update", alert, viewIds = listOf("$ids/install_confirm_question_update"))
        pass(3_000)
        assertOpen("OmniMonitor")
        goHome()
        show(installer, "OmniMonitor Do you want to uninstall this app? Cancel OK", alert)
        pass(900)
        assertEquals(GuardSurface.CHILD_SETTINGS.name, asked.first())
    }

    // ---- The owner's permission

    @Test
    fun theUpdateQuestion_opensTheOwnersWindow_onlyForTheOwner() {
        AppUpdateManager.config.beforeConfirm(context)
        assertFalse("nobody typed the PIN", OwnerWindow.isOpen())
        show(installer, "$label ?", alert)
        pass(3_000)
        assertOpen("an installer that nobody knows, after Download & Install")
        show(installer, "$label Do you want to uninstall this app? Cancel OK", alert)
        pass(900)
        assertEquals(GuardSurface.UNINSTALL.name, asked.first())

        TamperTimeout.onAttempt()
        OwnerSession.open()
        AppUpdateManager.config.beforeConfirm(context)
        assertTrue(OwnerWindow.isOpen())
        assertFalse("the owner ends the break", TamperTimeout.isActive())
        goHome()
        assertFalse(OwnerWindow.isOpen())
        assertFalse(OwnerWindow.isUpdateExpected())
    }

    @Test
    fun helpersOfAndroid_keepTheWindowOpen_andOtherAppsEndIt() {
        installHelper("com.maker.fingerprint")
        installHelper("com.example.game", 0)
        for (helper in listOf("com.android.vending", "com.google.android.gms", "com.vivo.permissionmanager", "com.iqoo.secure", "com.maker.fingerprint")) {
            OwnerWindow.open(endsOnLeave = true)
            pass(2_000)
            show(helper, "One moment", "com.maker.SomeDialog")
            assertTrue(helper, OwnerWindow.isOpen())
        }
        for ((other, page) in listOf(
            "com.android.vending" to "com.google.android.finsky.activities.MainActivity",
            "com.example.game" to "com.example.Game", launcher to "com.android.launcher3.Launcher"
        )) {
            OwnerWindow.open(endsOnLeave = true)
            pass(2_000)
            show(other, "Hello", page)
            assertFalse(other, OwnerWindow.isOpen())
        }
    }

    @Test
    fun aWindowThatRanOut_asksAgain_withoutABreak() {
        val page = "com.android.settings.applications.InstalledAppDetails"
        OwnerWindow.open(endsOnLeave = true)
        show(settings, "$label Force stop Uninstall", page)
        pass(OwnerWindow.TTL_MS + 1_000)
        show(settings, "$label Force stop Uninstall", page)
        pass(300)
        assertEquals(listOf<String?>(GuardSurface.APP_INFO.name), asked)
        assertFalse(TamperTimeout.isActive())
        // Coming back later is an attempt like any other.
        goHome()
        pass(6_000)
        show(settings, "$label Force stop Uninstall", page)
        pass(300)
        assertTrue(TamperTimeout.isActive())
    }

    @Test
    fun turningTheWatcherOnAgain_leavesOnlyItsOwnPageOpen() {
        val name = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, UrlBarGamingWatcherService::class.java), 0
        ).loadLabel(context.packageManager).toString()
        fun details() = show(settings, "$name Use $name", "com.android.settings.Settings\$AccessibilityDetailsSettingsActivity")
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
        // Android restarted it by itself.
        AccessibilityKeeper.onServiceStarted(context)
        assertFalse(OwnerWindow.isAccessibilityOpen())

        SelfProtection.setWatcherLost(context, true)
        AccessibilityKeeper.onServiceStarted(context)
        details()
        pass(2_000)
        assertOpen("just turned on")
        show(settings, "$label Force stop", "com.android.settings.applications.InstalledAppDetails")
        pass(300)
        assertEquals(listOf<String?>(GuardSurface.APP_INFO.name), asked)
        goHome()
        pass(6_000)
        asked.clear()
        TamperTimeout.clear()
        details()
        pass(300)
        assertEquals(listOf<String?>(GuardSurface.ACCESSIBILITY.name), asked)
    }

    // ---- Android 14's settings

    @Test
    fun permissionPages_haveASecondSign() {
        val words = mapOf(
            "usage_access" to "Usage access", "system_alert_window_settings" to "Display over other apps",
            "manager_battery_usage_unrestricted_title" to "Unrestricted", "manager_battery_usage_optimized_title" to "Optimized",
            "manager_battery_usage_restricted_title" to "Restricted"
        )
        val held = HeldAccess(usage = true, overlay = true, unrestrictedBattery = true)
        fun look(text: String, title: String, viewIds: Set<String> = emptySet(), now: HeldAccess = held) = SelfProtectionPolicy.surfaceOf(
            SystemPage(settings, text, title, "com.android.settings.SubSettings", viewIds), OwnLabels("OmniGuard", "S", "N"),
            SystemTermsReader { _, name -> words[name] }.termsFor(settings, ""), now
        )
        val header = setOf("com.android.settings:id/entity_header_title")
        assertEquals(GuardSurface.SPECIAL_ACCESS, look("OmniGuard Allow it", "Usage access", header))
        assertEquals(GuardSurface.SPECIAL_ACCESS, look("OmniGuard Allow it", "Display over other apps", header))
        assertNull("the list", look("Chess OmniGuard Maps", "Usage access"))
        assertNull("another app", look("Chess Allow it", "Usage access", header))
        assertNull("nothing to lose", look("OmniGuard Allow it", "Usage access", header, HeldAccess()))
        assertEquals(GuardSurface.SPECIAL_ACCESS, look("OmniGuard Unrestricted Optimized Restricted", "App battery usage"))
        assertNull(look("OmniGuard Unrestricted", "Apps"))
    }
}

package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.BuildConfig
import com.omniguard.app.GuardBootReceiver
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDevicePolicyManager

/** Adds what Robolectric leaves out, with Android's behavior: giving up Device Owner unsuspends nothing. */
@Implements(DevicePolicyManager::class)
class FakePolicyManager : ShadowDevicePolicyManager() {
    @Implementation
    override fun setPackagesSuspended(admin: ComponentName, packageNames: Array<String>, suspended: Boolean): Array<String> {
        val refused = packageNames.filter { it in stuck }
        (packageNames.toList() - refused.toSet()).forEach { if (suspended) Companion.suspended += it else Companion.suspended -= it }
        return refused.toTypedArray()
    }

    @Implementation
    override fun isPackageSuspended(admin: ComponentName, packageName: String): Boolean = packageName in suspended

    @Implementation
    fun getUserControlDisabledPackages(admin: ComponentName): List<String> = userControlDisabled

    @Implementation
    fun setUserControlDisabledPackages(admin: ComponentName, packages: List<String>) {
        userControlDisabled = packages
    }

    @Implementation
    fun clearDeviceOwnerApp(packageName: String) {
        suspendedWhenCleared = suspended.toSet()
    }

    @Implementation
    override fun removeActiveAdmin(admin: ComponentName) {
        adminRemoved = true
    }

    companion object {
        val suspended = mutableSetOf<String>()
        val stuck = mutableSetOf<String>()
        var userControlDisabled = emptyList<String>()
        var suspendedWhenCleared: Set<String>? = null
        var adminRemoved = false

        fun clear() {
            suspended.clear()
            stuck.clear()
            userControlDisabled = emptyList()
            suspendedWhenCleared = null
            adminRemoved = false
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], application = Application::class, shadows = [FakePolicyManager::class])
class SelfProtectionTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = SelfProtection.adminComponent(context)
    private val game = "com.example.racer"

    @Before
    fun setUp() = FakePolicyManager.clear()

    private fun makeDeviceOwner() = shadowOf(dpm).setDeviceOwner(admin)

    private fun installSuspendedGame() {
        shadowOf(context.packageManager).installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = game
                applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = game }
            }
        )
        FakePolicyManager.suspended += game
    }

    private fun restrictions() = context.getSystemService(UserManager::class.java).userRestrictions

    private fun events() = runBlocking { dao.getLockEventsBetween(0L, Long.MAX_VALUE).map { it.eventType } }

    @Test
    fun withoutAnyCredential_protectionTurnsItselfOff() = runBlocking {
        makeDeviceOwner()
        SelfProtection.setEnabled(context, true)
        DeviceOwnerEnforcer.applyChildHardening(context)
        SelfProtection.reconcile(context, dao)
        assertFalse(SelfProtection.isEnabled(context))
        assertFalse(DeviceOwnerEnforcer.isHardened(context))
    }

    @Test
    fun deviceOwnerThatComesAfterTheWebFilter_locksPrivateDnsToo() {
        WebGameBlocking.setSinkholeEnabled(context, true)
        makeDeviceOwner()
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
        DeviceOwnerEnforcer.applyChildHardening(context)
        assertTrue(restrictions().getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
        WebGameBlocking.setSinkholeEnabled(context, false)
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
    }

    @Test
    fun switchingOn_needsACredential_andLeavesRecoveryCodes() = runBlocking {
        switchProtection(context, dao, on = true)
        assertFalse(SelfProtection.isEnabled(context))
        ParentCommandEngine.setLocalParentPin(context, "4829")
        switchProtection(context, dao, on = true)
        assertTrue(SelfProtection.isEnabled(context))
        assertTrue(dao.getUnusedRecoveryCodes().isNotEmpty())
    }

    @Test
    fun becomingDeviceOwner_turnsProtectionOn_onlyWithACredential() = runBlocking {
        makeDeviceOwner()
        SelfProtection.onDeviceOwnerChanged(context, dao)
        assertFalse(SelfProtection.isEnabled(context))
        ParentCommandEngine.setLocalParentPin(context, "4829")
        SelfProtection.onDeviceOwnerChanged(context, dao)
        assertTrue(SelfProtection.isEnabled(context))
        assertTrue(dpm.isUninstallBlocked(admin, context.packageName))
        assertTrue(context.packageName in FakePolicyManager.userControlDisabled)
        assertTrue(restrictions().getBoolean(UserManager.DISALLOW_SAFE_BOOT))
    }

    @Test
    fun aSharedPhone_neverGetsFullLockdown() {
        makeDeviceOwner()
        assertTrue(
            DeviceOwnerEnforcer.applyChildHardening(context, DeviceOwnerTier.FULL_KIOSK_CHILD, hasUnlockPath = true, sharedPhoneOnly = true)
        )
        assertEquals(DeviceOwnerTier.UNINSTALL_GUARD_ONLY, DeviceOwnerEnforcer.getTier(context))
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES))
    }

    @Test
    fun usbDebugging_isBlockedOnlyWhenTheOwnerChoosesIt() {
        assertFalse("not without Device Owner", DeviceOwnerEnforcer.setDebuggingBlocked(context, true))
        makeDeviceOwner()
        fun blocked() = restrictions().getBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES)
        DeviceOwnerEnforcer.applyChildHardening(context)
        assertFalse(blocked())
        assertTrue(DeviceOwnerEnforcer.setDebuggingBlocked(context, true))
        DeviceOwnerEnforcer.applyChildHardening(context)
        assertTrue("it stays after the protection is applied again", blocked())
        assertFalse("the factory reset stays possible", restrictions().getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        DeviceOwnerEnforcer.setDebuggingBlocked(context, false)
        assertFalse(blocked())
        DeviceOwnerEnforcer.setDebuggingBlocked(context, true)
        DeviceOwnerEnforcer.releaseChildHardening(context)
        assertFalse("everything is lifted when protection ends", blocked() || DeviceOwnerEnforcer.isDebuggingBlocked(context))
    }

    @Test
    fun fullLockdown_needsAWayBack_andGoingBackLiftsIt() {
        makeDeviceOwner()
        val full = DeviceOwnerTier.FULL_KIOSK_CHILD
        assertFalse(DeviceOwnerEnforcer.applyChildHardening(context, full, hasUnlockPath = false, sharedPhoneOnly = false))
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        assertTrue(DeviceOwnerEnforcer.applyChildHardening(context, full, hasUnlockPath = true, sharedPhoneOnly = false))
        assertTrue(restrictions().getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        DeviceOwnerEnforcer.applyChildHardening(context, DeviceOwnerTier.UNINSTALL_GUARD_ONLY, sharedPhoneOnly = false)
        assertFalse(restrictions().getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        assertTrue(restrictions().getBoolean(UserManager.DISALLOW_SAFE_BOOT))
    }

    @Test
    fun givingUpDeviceOwner_unsuspendsAppsFirst() = runBlocking {
        makeDeviceOwner()
        installSuspendedGame()
        SelfProtection.setEnabled(context, true)
        DeviceOwnerEnforcer.applyChildHardening(context)
        assertTrue(SelfProtection.release(context, giveUpAdmin = true))
        assertEquals(emptySet<String>(), FakePolicyManager.suspendedWhenCleared)
        assertFalse(dpm.isUninstallBlocked(admin, context.packageName))
        assertFalse(context.packageName in FakePolicyManager.userControlDisabled)
        assertFalse(SelfProtection.isEnabled(context))
    }

    @Test
    fun deviceOwnerStays_whenAnAppCannotBeUnsuspended() = runBlocking {
        makeDeviceOwner()
        installSuspendedGame()
        FakePolicyManager.stuck += game
        SelfProtection.setEnabled(context, true)
        DeviceOwnerEnforcer.applyChildHardening(context)
        assertFalse(SelfProtection.release(context, giveUpAdmin = true))
        assertEquals(null, FakePolicyManager.suspendedWhenCleared)
        assertTrue(DeviceOwnerEnforcer.isHardened(context))
        assertTrue(SelfProtection.isEnabled(context))
    }

    @Test
    fun withoutDeviceOwner_releaseGivesUpDeviceAdmin() = runBlocking {
        shadowOf(dpm).setActiveAdmin(admin)
        SelfProtection.setEnabled(context, true)
        assertTrue(SelfProtection.release(context, giveUpAdmin = false))
        assertFalse(FakePolicyManager.adminRemoved)
        assertTrue(SelfProtection.release(context, giveUpAdmin = true))
        assertTrue(FakePolicyManager.adminRemoved)
        assertTrue(SelfProtection.wasJustReleased())
    }

    @Test
    fun deactivatingInSettings_isInterrupted_untilTheOwnerOpenedThePages() {
        var closed = 0
        OmniDeviceAdminReceiver.leaveSettings = { closed++; true }
        val receiver = OmniDeviceAdminReceiver()
        val request = Intent(android.app.admin.DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED)
        receiver.onDisableRequested(context, request)
        assertEquals("not protected", 0, closed)
        SelfProtection.setEnabled(context, true)
        assertTrue(receiver.onDisableRequested(context, request).isNotBlank())
        assertEquals(1, closed)
        OwnerWindow.open(endsOnLeave = true)
        receiver.onDisableRequested(context, request)
        assertEquals("the owner is allowed", 1, closed)
    }

    @Test
    fun losingDeviceAdmin_isReported_onlyWhenItWasNotTheOwner() {
        SelfProtection.setEnabled(context, true)
        val gone = Intent(android.app.admin.DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLED)
        OwnerWindow.open(endsOnLeave = true)
        OmniDeviceAdminReceiver().onDisabled(context, gone)
        waitFor { "DEVICE_ADMIN_OFF" in events() }
        assertFalse("DEVICE_ADMIN_REMOVED" in events())
        OwnerWindow.close()
        OmniDeviceAdminReceiver().onDisabled(context, gone)
        waitFor { "DEVICE_ADMIN_REMOVED" in events() }
    }

    private fun waitFor(what: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!what()) {
            assertTrue("timed out", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    @Test
    fun ownerWindow_endsByTimeByLeavingAndByClosing() {
        OwnerWindow.open(endsOnLeave = false, nowElapsedMs = 1_000)
        assertTrue(OwnerWindow.isOpen(1_000 + OwnerWindow.TTL_MS - 1))
        assertFalse(OwnerWindow.isOpen(1_000 + OwnerWindow.TTL_MS))
        assertFalse("a clock that went back", OwnerWindow.isOpen(999))
        OwnerWindow.onLeftForAnotherApp()
        assertTrue(OwnerWindow.isOpen(1_001))
        OwnerWindow.open(endsOnLeave = true, nowElapsedMs = 1_000)
        OwnerWindow.onLeftForAnotherApp()
        assertFalse(OwnerWindow.isOpen(1_001))
    }

    private fun enabledServices() =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)

    @Test
    fun accessibilityService_comesBack_onlyWithThePermission_andNotForEver() {
        val talkBack = "com.example.talkback/com.example.talkback.Service"
        fun turnOff() = Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, talkBack)
        turnOff()
        SelfProtection.setEnabled(context, true)
        AccessibilityKeeper.onServiceStarted(context)
        OwnerWindow.close()
        assertFalse(AccessibilityKeeper.restoreIfStopped(context, 0))

        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        assertTrue(AccessibilityKeeper.restoreIfStopped(context, 0))
        assertTrue(enabledServices().startsWith("$talkBack:"))
        assertTrue(UrlBarGamingWatcherService::class.java.name in enabledServices())
        assertFalse("it is on already", AccessibilityKeeper.restoreIfStopped(context, 1))
        repeat(4) { turnOff(); assertTrue(AccessibilityKeeper.restoreIfStopped(context, 2)) }
        turnOff()
        assertFalse("too often", AccessibilityKeeper.restoreIfStopped(context, 3))
        assertTrue(AccessibilityKeeper.restoreIfStopped(context, 60 * 60_000L + 5))
    }

    @Test
    fun accessibilityService_staysOff_whenTheOwnerTurnedItOff() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        SelfProtection.setEnabled(context, true)
        AccessibilityKeeper.onServiceStarted(context)
        AccessibilityKeeper.onServiceStopped(context) // The first start opened the owner's window.
        OwnerWindow.close()
        assertFalse(AccessibilityKeeper.restoreIfStopped(context, 0))
    }

    @Test
    fun aRestartOfTheService_opensNoWindow() {
        AccessibilityKeeper.onServiceStarted(context)
        assertTrue(OwnerWindow.isOpen())
        OwnerWindow.close()
        AccessibilityKeeper.onServiceStarted(context)
        assertFalse(OwnerWindow.isOpen())
    }

    @Test
    fun preflight_namesWhatStopsTheCommand() {
        val good = DeviceOwnerPreflight.checks(PreflightFacts(true, 1, true, listOf("Google")))
        assertTrue(good.none { it.ok == false })
        assertTrue("accounts can only be checked by the owner", good.any { it.ok == null && "Google" in it.text })
        val bad = DeviceOwnerPreflight.checks(PreflightFacts(false, 2, false, emptyList()))
        assertEquals(3, bad.count { it.ok == false })
        assertTrue(DeviceOwnerPreflight.read(context).mainUser)
    }

    @Test
    fun health_reportsMissingDeviceAdmin_andUsbDebugging_whenProtected() {
        fun reasons() = ProtectionHealthMonitor.evaluate(context, true, true, true, 0L).degradedReasons
        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)
        assertFalse("DEVICE_ADMIN_INACTIVE" in reasons())
        SelfProtection.setEnabled(context, true)
        assertTrue(reasons().containsAll(listOf("DEVICE_ADMIN_INACTIVE", "ADB_DEBUGGING_ENABLED")))
        makeDeviceOwner()
        assertFalse("ADB_DEBUGGING_ENABLED" in reasons())
    }

    @Test
    fun manifest_letsAndroidTalkToTheReceivers() {
        val pm = context.packageManager
        val receiver = pm.getReceiverInfo(admin, PackageManager.GET_META_DATA)
        assertEquals(Manifest.permission.BIND_DEVICE_ADMIN, receiver.permission)
        assertTrue(receiver.exported)
        assertTrue(receiver.metaData.getInt("android.app.device_admin") != 0)
        val info = android.app.admin.DeviceAdminInfo(context, pm.queryBroadcastReceivers(
            Intent(android.app.admin.DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED).setPackage(context.packageName), PackageManager.GET_META_DATA
        ).single())
        assertTrue("onDisableRequested locks the screen", info.usesPolicy(android.app.admin.DeviceAdminInfo.USES_POLICY_FORCE_LOCK))
        val ownerChanged = pm.queryBroadcastReceivers(
            Intent(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED).setPackage(context.packageName), 0
        )
        assertEquals(GuardBootReceiver::class.java.name, ownerChanged.single().activityInfo.name)
        val requested = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toSet()
        assertTrue(requested.containsAll(setOf(Manifest.permission.WRITE_SECURE_SETTINGS, Manifest.permission.REQUEST_DELETE_PACKAGES)))
        assertEquals(if (BuildConfig.SHARED_PHONE_ONLY) "com.omniguard.shared" else "com.omniguard.app", context.packageName)
        assertNotNull(SelfProtection.requestAdminIntent(context).getParcelableExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName::class.java))
    }
}

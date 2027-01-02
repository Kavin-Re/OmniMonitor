package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.update.ReleaseUpdater.Progress
import com.omnimonitor.app.core.update.UpdateReceiver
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class UpdateInstallReceiverTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = shadowOf(context as Application)
    private val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL").setPackage("com.google.android.packageinstaller")
    private val staged = File(context.filesDir, "ota/update.apk")
    private val originalForeground = UpdateReceiver.isInForeground

    @Before
    fun setUp() {
        app.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        installActivity("com.google.android.packageinstaller", ApplicationInfo.FLAG_SYSTEM)
        staged.parentFile!!.mkdirs()
        staged.writeText("apk")
        context.getSharedPreferences("omniguard_ota_prefs", Context.MODE_PRIVATE).edit()
            .putInt("session_id", 7).putString("attempt", "x").putString("last_available_tag", "v9.0.0").commit()
        UpdateReceiver.isInForeground = { true }
    }

    @After
    fun tearDown() {
        UpdateReceiver.isInForeground = originalForeground
    }

    private fun installActivity(pkg: String, appFlags: Int) {
        val pm = shadowOf(context.packageManager)
        pm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; flags = appFlags }
        })
        val name = ComponentName(pkg, "$pkg.InstallStart")
        pm.addOrUpdateActivity(ActivityInfo().apply { packageName = pkg; this.name = name.className; exported = true; applicationInfo = ApplicationInfo().apply { packageName = pkg; flags = appFlags } })
        pm.addIntentFilterForActivity(name, IntentFilter(confirm.action).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    private fun report(status: Int, userInitiated: Boolean = true, dialog: Intent? = confirm, session: Int = 7) =
        UpdateInstallReceiver().onReceive(
            context,
            Intent(UpdateReceiver.ACTION_INSTALL_STATUS)
                .putExtra(PackageInstaller.EXTRA_STATUS, status)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, session)
                .putExtra(UpdateReceiver.EXTRA_USER_INITIATED, userInitiated)
                .putExtra(Intent.EXTRA_INTENT, dialog)
        )

    private fun posted() = notifications.getNotification(AppUpdateManager.config.notificationId)

    private fun failures() = runBlocking {
        AppDatabase.getInstance(context).lockDao().getLockEventsBetween(0L, Long.MAX_VALUE).count { it.eventType == "OTA_FAILED" }
    }

    private fun waitForFailure() {
        val end = System.nanoTime() + 5_000_000_000L
        while (failures() == 0 && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(1, failures())
    }

    @Test
    fun askedByTheUserInTheApp_theDialogOpens() {
        report(PackageInstaller.STATUS_PENDING_USER_ACTION)
        val started = app.nextStartedActivity
        assertEquals(confirm.action, started.action)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, started.flags)
        assertNull(posted())
        assertEquals(Progress.WAITING_FOR_USER, AppUpdateManager.progress.value)
        assertTrue(staged.exists())
    }

    @Test
    fun theOwnersWindow_isOpenBeforeTheDialog_andNotForANotification() {
        OwnerSession.open()
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = false)
        assertFalse(OwnerWindow.isOpen())
        assertFalse(OwnerWindow.isUpdateExpected())
        report(PackageInstaller.STATUS_PENDING_USER_ACTION)
        assertEquals(confirm.action, app.nextStartedActivity.action)
        assertTrue(OwnerWindow.isOpen())
        assertTrue(OwnerWindow.isUpdateExpected())
    }

    @Test
    fun inTheBackground_aNotificationAsks_becauseAndroidDropsTheDialog() {
        UpdateReceiver.isInForeground = { false }
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = true)
        assertNull(app.nextStartedActivity)
        val tap = shadowOf(posted().contentIntent)
        assertTrue(tap.isActivityIntent)
        assertTrue(tap.isImmutable)
        assertEquals(confirm.action, tap.savedIntent.action)
    }

    @Test
    fun theDailyCheck_neverOpensADialogByItself() {
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = false)
        assertNull(app.nextStartedActivity)
        assertNotNull(posted())
    }

    @Test
    fun withoutNotifications_appUpdatesSaysWhatToDo() {
        notifications.setNotificationsEnabled(false)
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = false)
        assertNull(posted())
        assertTrue("notifications are off" in AppUpdateManager.lastError(context)!!)
    }

    @Test
    fun onlyASystemDialogIsOpened() {
        installActivity("com.example.evil", 0)
        for (bad in listOf(null, Intent("x.UNKNOWN"), Intent(confirm).setPackage("com.example.evil"), Intent(context, LockedAppActivity::class.java))) {
            assertNull(UpdateReceiver.systemConfirmIntent(context, bad))
        }
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, dialog = Intent(confirm).setPackage("com.example.evil"))
        assertNull(app.nextStartedActivity)
        assertNull(posted())
        waitForFailure()
    }

    @Test
    fun theDialogGetsNoAccessToOurFiles() {
        val file = Uri.parse("content://${context.packageName}.fileprovider/exports/a.csv")
        val loaded = Intent(confirm).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        loaded.clipData = ClipData.newRawUri("", file)
        val clean = UpdateReceiver.systemConfirmIntent(context, loaded)!!
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, clean.flags)
        assertNull(clean.clipData)
    }

    @Test
    fun failure_isLoggedAndShown() {
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = false)
        report(PackageInstaller.STATUS_FAILURE_STORAGE)
        assertEquals("There is not enough free storage for the update.", AppUpdateManager.lastError(context))
        assertEquals("v9.0.0", AppUpdateManager.lastAvailableTag(context))
        assertFalse(staged.exists())
        assertNull(posted())
        assertEquals(Progress.IDLE, AppUpdateManager.progress.value)
        waitForFailure()
        assertTrue("may work tomorrow", AppUpdateManager.isBackgroundDue(context, "x", Long.MAX_VALUE))
    }

    @Test
    fun cancel_keepsTheFile_andAnUnusableFileIsNotOfferedAgain() {
        report(PackageInstaller.STATUS_FAILURE_ABORTED)
        assertTrue(staged.exists())
        waitForFailure()
        report(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
        assertFalse(AppUpdateManager.isBackgroundDue(context, "x", Long.MAX_VALUE))
    }

    @Test
    fun success_cleansUp() {
        report(PackageInstaller.STATUS_PENDING_USER_ACTION, userInitiated = false)
        report(PackageInstaller.STATUS_SUCCESS)
        assertFalse(staged.exists())
        assertNull(posted())
        assertNull(AppUpdateManager.lastAvailableTag(context))
        assertEquals(0, failures())
    }

    @Test
    fun reportsOfReplacedSessions_changeNothing() {
        report(PackageInstaller.STATUS_FAILURE_ABORTED, session = 6)
        report(PackageInstaller.STATUS_SUCCESS, session = -1)
        assertTrue(staged.exists())
        assertNull(AppUpdateManager.lastError(context))
    }

    private fun refuse(reason: Int?, message: String = "", status: Int = PackageInstaller.STATUS_FAILURE_ABORTED) =
        UpdateInstallReceiver().onReceive(
            context,
            Intent(UpdateReceiver.ACTION_INSTALL_STATUS)
                .putExtra(PackageInstaller.EXTRA_STATUS, status)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, 7)
                .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, message)
                .apply { reason?.let { putExtra(UpdateReceiver.EXTRA_VERIFICATION_REASON, it) } }
        )

    @Test
    fun developerVerification_isExplainedOnce_andTheWorkerStops() {
        val prefs = context.getSharedPreferences("omniguard_ota_prefs", Context.MODE_PRIVATE)
        // The user started it, so the worker has not counted this release yet.
        prefs.edit().remove("attempt").putString("session_attempt", "sha").commit()
        assertTrue(AppUpdateManager.isBackgroundDue(context, "sha", Long.MAX_VALUE))
        refuse(UpdateReceiver.VERIFICATION_DEVELOPER_BLOCKED)
        assertTrue(AppUpdateManager.status(context).refusedByVerification)
        assertFalse(AppUpdateManager.isBackgroundDue(context, "sha", Long.MAX_VALUE))
        assertTrue(AppUpdateManager.isBackgroundDue(context, "sha of the next release", Long.MAX_VALUE))
        assertNotNull(posted())

        notifications.setNotificationsEnabled(true)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        refuse(null, "INSTALL_FAILED_VERIFICATION_FAILURE")
        assertNull("the same release is not announced twice", posted())
        assertTrue(AppUpdateManager.status(context).refusedByVerification)

        prefs.edit().putString("last_available_tag", "v9.1.0").commit()
        assertFalse(AppUpdateManager.status(context).refusedByVerification)
    }

    @Test
    fun anUnfinishedCheck_isTriedAgain_andCancelIsNoRefusal() {
        refuse(UpdateReceiver.VERIFICATION_NO_NETWORK)
        assertTrue("could not check" in AppUpdateManager.lastError(context)!!)
        assertTrue(AppUpdateManager.isBackgroundDue(context, "x", Long.MAX_VALUE))
        refuse(null, "INSTALL_FAILED_ABORTED: User rejected permissions")
        assertEquals("The update was not confirmed.", AppUpdateManager.lastError(context))
        assertFalse(AppUpdateManager.status(context).refusedByVerification)
        assertNull(posted())
    }
}

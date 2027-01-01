package com.omnimonitor.app.core.monitoring

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.service.quicksettings.Tile
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.OmniViewModel
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.permissions.PermissionStep
import com.omnimonitor.app.telemetry.gnss.GnssTelemetry
import com.omnimonitor.app.ui.screens.SetupWizardScreen
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/** M-02, M-03 and M-04. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SetupAndLiveMonitorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val app get() = shadowOf(context)
    private val notices get() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
        .map { shadowOf(it).contentTitle.toString() }

    @After
    fun tearDown() {
        LiveMonitorControl.foreground = androidx.core.app.ServiceCompat::startForeground
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.let { field ->
            (field.get(null) as? AppDatabase)?.close()
            field.set(null, null)
        }
    }

    // M-02

    @Test
    fun everyStepCanBeDone() {
        for (step in PermissionStep.entries) {
            val intent = step.settingsIntent(context)
            assertNotNull(step.name, intent.action)
            val declared = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty()
            assertTrue(step.name, step.permissions.all { it in declared })
        }
    }

    @Test
    fun comingBackFromTheSettingsUpdatesTheStep() {
        ShadowSettings.setCanDrawOverlays(false)
        app.denyPermissions(Manifest.permission.READ_PHONE_STATE)
        val ops = shadowOf(context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager)
        fun usageAccess(mode: Int) = ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, mode)
        usageAccess(AppOpsManager.MODE_ERRORED)
        compose.setContent { SetupWizardScreen() }
        val allowed = PermissionStep.entries.count { it.isGranted(context) }
        compose.onNode(hasText("$allowed of 7 allowed", substring = true)).assertExists()
        // Usage Access is the first step and opens its page.
        compose.onAllNodesWithText("Allow")[0].assertIsEnabled().performClick()
        assertEquals(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS, app.nextStartedActivity.action)
        usageAccess(AppOpsManager.MODE_ALLOWED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNode(hasText("${allowed + 1} of 7 allowed", substring = true)).assertExists()
        compose.onAllNodesWithText("Allowed")[0].assertIsNotEnabled()
    }

    // M-03

    private fun started(): List<String> = generateSequence { app.nextStartedService }.map { it.component!!.shortClassName.substringAfterLast('.') }.toList()

    private fun boot(action: String) = BootReceiver().onReceive(context, Intent(action))

    @Test
    fun theChoiceSurvivesARestartAndAnUpdate() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ShadowSettings.setCanDrawOverlays(true)
        boot(Intent.ACTION_BOOT_COMPLETED)
        assertEquals("nobody asked for it", emptyList<String>(), started())
        LiveMonitorControl.start(context)
        LiveMonitorControl.startHud(context)
        started()
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            boot(action)
            assertEquals(listOf("LiveMonitorService", "FloatingHudService"), started())
        }
        LiveMonitorControl.stop(context)
        LiveMonitorControl.stopHud(context)
        started()
        boot(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(emptyList<String>(), started())
    }

    @Test
    fun aRefusedStartIsANoticeAndNoCrash() {
        LiveMonitorControl.foreground = { _, _, _, _ -> throw android.app.ForegroundServiceStartNotAllowedException("background") }
        app.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        LiveMonitorControl.start(context)
        val service = Robolectric.buildService(LiveMonitorService::class.java).create().get()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
        assertFalse(LiveMonitorService.isRunning.value)
        assertTrue(LiveMonitorControl.isPaused(context))
        assertEquals(listOf("Live Monitor is paused"), notices)
        // Opening the app starts it again, and the notice goes away.
        LiveMonitorControl.foreground = { _, _, _, _ -> }
        started()
        LiveMonitorControl.resume(context)
        assertEquals(listOf("LiveMonitorService"), started())
        assertTrue(LiveMonitorControl.enterForeground(service, 1, android.app.Notification()))
        assertEquals(emptyList<String>(), notices)
    }

    @Test
    fun theTileAndTheStopButtonReallyStop() {
        val tile = Robolectric.setupService(LiveMonitorTileService::class.java)
        tile.onClick()
        assertTrue(LiveMonitorControl.isWanted(context))
        assertEquals(listOf("LiveMonitorService"), started())
        assertNull("the tile no longer opens the app", app.nextStartedActivity)
        val service = Robolectric.buildService(LiveMonitorService::class.java).create().get()
        service.onStartCommand(Intent().setAction(LiveMonitorService.ACTION_STOP), 0, 1)
        assertFalse(LiveMonitorControl.isWanted(context))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state.coerceAtMost(Tile.STATE_INACTIVE))
    }

    // M-04

    private fun gpsRequests() =
        shadowOf(context.getSystemService(LocationManager::class.java)).getLocationRequests(LocationManager.GPS_PROVIDER).size

    @Test
    fun theReceiverRunsOnlyWhileThePageIsOpen() = runTest {
        app.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val gnss = GnssTelemetry(context)
        val shared = gnss.observe().stateIn(backgroundScope, SharingStarted.WhileSubscribed(5_000), com.omnimonitor.app.telemetry.gnss.GnssSnapshot())
        runCurrent()
        assertEquals(0, gpsRequests())
        val page = launch(start = CoroutineStart.UNDISPATCHED) { shared.collect {} }
        runCurrent()
        assertEquals(1, gpsRequests())
        assertTrue(shared.value.hasLocationPermission)
        page.cancel()
        advanceTimeBy(4_900)
        assertEquals("turning the phone must not restart it", 1, gpsRequests())
        advanceTimeBy(200)
        assertEquals(0, gpsRequests())
    }

    @Test
    fun otherPagesAskForNoPosition() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        app.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        org.robolectric.shadows.ShadowEnvironment.addExternalDir("sdcard")
        val store = ViewModelStore()
        val vm = androidx.lifecycle.ViewModelProvider(store, androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory(context))[OmniViewModel::class.java]
        compose.setContent {
            val state by vm.uiState.collectAsState()
            Text("${state.battery.levelPercent}%")
        }
        compose.waitForIdle()
        assertEquals(0, gpsRequests())
        store.clear()
    }
}

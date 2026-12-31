package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.omniguard.app.AppUpdateWorker
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppUpdateCardTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(text: String) = compose.waitUntil(30_000) { shows(text) }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
    }

    private fun showCard() = compose.setContent {
        val gate = rememberOwnerGate(AppDatabase.getInstance(context).lockDao())
        OwnerGateDialog(gate)
        Column(Modifier.verticalScroll(rememberScrollState())) { AppUpdateCard(gate, refreshKey = null, onMessage = {}) }
    }

    private fun enterPin() {
        compose.waitUntil(30_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(OWNER_GATE_INPUT_TAG).performTextInput("4829")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
    }

    private fun known(tag: String?, error: String? = null) =
        context.getSharedPreferences("omniguard_ota_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_available_tag", tag).putString("last_error", error)
            .putLong("last_check_utc", System.currentTimeMillis()).commit()

    @Test
    fun theSwitch_needsThePin_andStopsTheDailyCheck() {
        AppUpdateWorker.sync(context)
        fun active() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppUpdateWorker.WORK_NAME).get().any { !it.state.isFinished }
        assertTrue(active())
        showCard()
        waitFor("Not checked yet")
        assertTrue(shows("${BuildConfig.VERSION_NAME} (version code ${BuildConfig.VERSION_CODE})"))
        assertFalse(shows("Download & Install"))
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(AppUpdateManager.isAutoUpdateEnabled(context))
        enterPin()
        compose.waitUntil(30_000) { !AppUpdateManager.isAutoUpdateEnabled(context) }
        compose.waitUntil(30_000) { !active() }
    }

    @Test
    fun aKnownUpdate_canBeInstalled_andItsErrorIsShown() {
        known("v9.0.0", "This phone blocked the update.")
        showCard()
        waitFor("Update v9.0.0 available")
        assertTrue(shows("This phone blocked the update."))
        assertTrue(shows("Download & Install"))
        compose.runOnUiThread { AppUpdateManager.recordError(context, "Something newer") }
        waitFor("Something newer")
    }

    @Test
    fun withoutThePermission_theButtonOpensItsPage() {
        shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
        known("v9.0.0")
        showCard()
        waitFor("Install unknown apps")
        assertFalse(shows("Download & Install"))
        compose.onNodeWithText("Allow \"Install unknown apps\"").performScrollTo().performClick()
        enterPin()
        compose.waitUntil(30_000) { shadowOf(compose.activity).peekNextStartedActivity() != null }
        val started = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, started.action)
        assertEquals("package:${context.packageName}", started.dataString)
        assertTrue("a child's phone would close the page", OwnerWindow.isOpen())
    }

    @Test
    fun theGuardTabHasTheSection() {
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 3) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("App Updates"))
        assertTrue(shows("Check for Updates"))
    }
}

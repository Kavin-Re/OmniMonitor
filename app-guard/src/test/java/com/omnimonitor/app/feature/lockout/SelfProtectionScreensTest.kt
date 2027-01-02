package com.omnimonitor.app.feature.lockout

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [30, 34], application = android.app.Application::class)
class OwnerPageScreenTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()

    private fun launch() = ActivityScenario.launch<LockedAppActivity>(
        LockedAppActivity.ownerPageIntent(context, GuardSurface.APP_INFO, SelfProtectionPolicy.SETTINGS)
    )

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Before
    fun setUp() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking { GameLockoutCoordinator.ensureDefaultGamesPool(context) }
    }

    @Test
    fun theRightPin_opensThePage_andGrantsNoAppTime() {
        launch().use { scenario ->
            lateinit var activity: LockedAppActivity
            scenario.onActivity { activity = it }
            compose.waitOnMain(30_000) { shows(GuardSurface.APP_INFO.explanation) }
            assertFalse(shows("Fingerprint"))
            compose.onAllNodesWithTag(keyTag(OWNER_PAGE_INPUT_TAG, 4)).assertCountEquals(0)
            compose.onNodeWithText(PARENT_DOOR_LABEL).performScrollTo().performClick()
            compose.typeCode(OWNER_PAGE_INPUT_TAG, "1111")
            compose.onNodeWithText("Open Page").performScrollTo().performClick()
            compose.waitOnMain(30_000) { shows("That PIN did not match") }
            assertFalse(OwnerWindow.isOpen())
            compose.typeCode(OWNER_PAGE_INPUT_TAG, "4829")
            compose.onNodeWithText("Open Page").performScrollTo().performClick()
            compose.waitOnMain(30_000) { activity.isFinishing }
            assertTrue(OwnerWindow.isOpen())
            assertTrue(runBlocking { dao.getActiveTimers() }.isEmpty())
        }
    }

    @Test
    fun aRunningPass_doesNotOpenThePage() {
        runBlocking {
            val now = TrustedTimeClock.now().trustedUtcMs
            GrantsLedger.startPass(
                context, TimedPassAndFriction.createTimedPass(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, 15, now, "test")
            )
        }
        launch().use { scenario ->
            compose.waitOnMain(30_000) { shows("This page is for a parent") }
            compose.mainClock.advanceTimeBy(5_000)
            compose.waitForIdle()
            scenario.onActivity { assertFalse(it.isFinishing) }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfProtectionCardTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private var message = ""

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(text: String) = compose.waitOnMain(30_000) { shows(text) }

    private fun showCard() {
        val dao = AppDatabase.getInstance(context).lockDao()
        compose.setContent {
            val gate = rememberOwnerGate(dao)
            OwnerGateDialog(gate)
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelfProtectionCard(gate, dao, refreshKey = null, onMessage = { message = it }, onChanged = {})
            }
        }
    }

    private fun unlock() {
        waitFor("Unlock to see and change this.")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitOnMain(30_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.typeCode(OWNER_GATE_INPUT_TAG, "4829")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.waitOnMain(30_000) { shows("Stronger Protection") }
    }

    @Test
    fun anUnlockedAction_runsOnTheMainThread() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        var ranOn: Thread? = null
        val dao = AppDatabase.getInstance(context).lockDao()
        compose.setContent {
            val gate = rememberOwnerGate(dao)
            OwnerGateDialog(gate)
            LaunchedEffect(Unit) { gate.require("Test") { ranOn = Thread.currentThread() } }
        }
        compose.waitOnMain(30_000) { compose.onAllNodesWithTag(OWNER_GATE_INPUT_TAG).fetchSemanticsNodes().isNotEmpty() }
        compose.typeCode(OWNER_GATE_INPUT_TAG, "4829")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.waitOnMain(30_000) { ranOn != null }
        assertEquals(android.os.Looper.getMainLooper().thread, ranOn)
    }

    @Test
    fun twoQuickTouchesOnTheNumberKeys_bothCount() {
        var code by androidx.compose.runtime.mutableStateOf("")
        compose.setContent { OwnerCodeField(code, { code = it }, "pin", onDone = {}) }
        compose.mainClock.autoAdvance = false
        val keys = listOf(4, 8).map { compose.onNode(hasTestTag(keyTag("pin", it))).fetchSemanticsNode() }
        // Both touches arrive before the next frame.
        compose.runOnUiThread { keys.forEach { it.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!() } }
        assertEquals("48", code)
    }

    @Test
    fun openAccounts_opensTheOwnersWindowFirst_andEndsTheBreak() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        SelfProtection.setEnabled(context, true)
        showCard()
        unlock()
        compose.onNodeWithText("Stronger Protection With a Computer").performScrollTo().performClick()
        waitFor("Open Accounts")
        OwnerWindow.close()
        TamperTimeout.onAttempt()
        compose.onNodeWithText("Open Accounts").performScrollTo().performClick()
        val app = shadowOf(context as android.app.Application)
        compose.waitOnMain(30_000) { app.peekNextStartedActivity() != null }
        assertEquals(android.provider.Settings.ACTION_SYNC_SETTINGS, app.nextStartedActivity.action)
        assertTrue(OwnerWindow.isOpen())
        assertFalse(TamperTimeout.isActive())
    }

    @Test
    fun withoutAPin_protectionCannotBeTurnedOn() {
        showCard()
        waitFor("Set a parent PIN or codes from a second phone first.")
        compose.onNode(isToggleable()).performClick()
        compose.waitOnMain(30_000) { message.isNotEmpty() }
        assertFalse(SelfProtection.isEnabled(context))
    }

    @Test
    fun withoutDeviceOwner_itLeadsToDeviceAdminAndTheService() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        showCard()
        unlock()
        compose.onNode(isToggleable()).performClick()
        waitFor("Not finished")
        assertTrue(SelfProtection.isEnabled(context))
        assertTrue(shows("Turn On in Accessibility"))
        compose.onNodeWithText("Turn On Uninstall Protection").performScrollTo().performClick()
        val started = shadowOf(compose.activity).nextStartedActivityForResult.intent
        assertEquals(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN, started.action)
        assertEquals("Android ignores the request in a new task", 0, started.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun thePinForAllOfSettings_isOffUntilTheOwnerTurnsItOn() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        SelfProtection.setEnabled(context, true)
        showCard()
        unlock()
        waitFor("Ask for the PIN before all of Settings")
        assertFalse(SelfProtection.settingsNeedPin(context))
        compose.onAllNodes(isToggleable())[1].performScrollTo().performClick()
        compose.waitOnMain(30_000) { SelfProtection.settingsNeedPin(context) }
        // Turning it off needs the owner too.
        OwnerSession.clear()
        waitFor("Unlock to see and change this.")
        assertFalse(shows("Ask for the PIN before all of Settings"))
    }

    @Test
    fun computerSetup_showsTheCommandOfThisFlavor() {
        showCard()
        waitFor("Stronger Protection")
        compose.onNodeWithText("Stronger Protection With a Computer").performScrollTo().performClick()
        waitFor("dpm set-device-owner ${context.packageName}/com.omnimonitor.app.feature.lockout.OmniDeviceAdminReceiver")
    }

    @Test
    fun asDeviceOwner_oneSwitchHardens_andRemovalNeedsThePin() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        shadowOf(dpm).setDeviceOwner(SelfProtection.adminComponent(context))
        showCard()
        unlock()
        compose.onNode(isToggleable()).performClick()
        waitFor("Cannot be uninstalled")
        assertTrue(DeviceOwnerEnforcer.isHardened(context))
        // Locked again, the card does not tell that there is a way to remove the app.
        OwnerSession.clear()
        waitFor("Unlock to see and change this.")
        for (hint in listOf("Remove", "uninstall", "Device Owner", "device admin")) assertFalse(hint, shows(hint))
        unlock()
        waitFor("Remove OmniGuard…")
        compose.onNodeWithText("Remove OmniGuard…").performScrollTo().performClick()
        waitFor("Remove OmniGuard?")
        compose.onNode(hasText("Remove") and hasAnyAncestor(isDialog())).performClick()
        compose.waitOnMain(30_000) { "Protection is off" in message }
        assertFalse(DeviceOwnerEnforcer.isHardened(context))
        assertEquals(Intent.ACTION_DELETE, shadowOf(compose.activity).nextStartedActivity.action)
    }

    @Test
    fun aSharedPhoneThatWasMadeAChilds_canGoBack() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        showCard()
        unlock()
        waitFor("Stronger Protection")
        if (!BuildConfig.SHARED_PHONE_ONLY) {
            compose.waitForIdle()
            assertFalse("the Family tab does this", shows("Use as a Shared Phone"))
            return
        }
        waitFor("Use as a Shared Phone")
        compose.onNodeWithText("Use as a Shared Phone").performScrollTo().performClick()
        compose.waitOnMain(30_000) { ParentCommandEngine.getRole(context) == DeviceRole.STANDALONE }
    }
}

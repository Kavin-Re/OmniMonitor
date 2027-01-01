package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SetupPlanTest {
    @get:Rule(order = 0) val state = GuardStateRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val nothing = LiveAccess(false, false, false, false, false, false, false)
    private val everything = LiveAccess(true, true, true, true, true, true, false)

    private fun facts(
        access: LiveAccess = nothing, sdk: Int = 35, maker: String = "motorola", refused: Set<SetupStep> = emptySet(),
        fromFile: Boolean = true, makerDone: Boolean = false, running: Boolean = true, forbidden: Boolean = false, proof: Boolean = false
    ) = SetupFacts(access, sdk, maker, fromFile, refused, makerDone, running, false, false, true, forbidden, proof)

    private fun next(f: SetupFacts) = SetupPlan.of(f).next

    @Test
    fun theOrderOnEachMaker_withDeviceAdminAfterTheSwitches() {
        val moto = listOf(
            SetupStep.USAGE, SetupStep.NOTIFICATIONS, SetupStep.WATCHER, SetupStep.OVERLAY, SetupStep.BATTERY, SetupStep.SERVICE,
            SetupStep.DEVICE_ADMIN, SetupStep.PROOF
        )
        assertEquals(moto, SetupPlan.of(facts()).steps)
        for (maker in listOf("Xiaomi", "POCO", "samsung", "OnePlus", "realme", "vivo")) {
            assertEquals(maker, moto.toMutableList().apply { add(5, SetupStep.MAKER) }, SetupPlan.of(facts(maker = maker)).steps)
        }
        assertFalse(SetupStep.DEVICE_ADMIN in SetupPlan.of(facts(access = nothing.copy(deviceOwner = true))).steps)
    }

    @Test
    fun restrictedSettingsComeFirst_onlyAfterAndroidRefusedASwitch() {
        assertEquals(SetupStep.USAGE, next(facts()))
        assertEquals(SetupStep.RESTRICTED, next(facts(refused = setOf(SetupStep.USAGE))))
        assertEquals("from a store", SetupStep.USAGE, next(facts(refused = setOf(SetupStep.USAGE), fromFile = false)))
        assertEquals("Android 14 does not guard Usage Access", SetupStep.USAGE, next(facts(refused = setOf(SetupStep.USAGE), sdk = 34)))
        val usageOn = nothing.copy(usage = true, notifications = true)
        assertEquals(SetupStep.RESTRICTED, next(facts(usageOn, sdk = 33, refused = setOf(SetupStep.WATCHER))))
        assertEquals(SetupStep.WATCHER, next(facts(usageOn, sdk = 32, refused = setOf(SetupStep.WATCHER))))
        assertEquals("on after all", SetupStep.WATCHER, next(facts(usageOn, refused = setOf(SetupStep.USAGE))))
    }

    @Test
    fun theCardStaysWhileAnythingIsOpen() {
        val done = facts(everything, proof = true)
        assertFalse(SetupPlan.of(done).isVisible)
        assertEquals(SetupStep.WATCHER, next(done.copy(access = everything.copy(watcher = false))))
        assertEquals(SetupStep.DEVICE_ADMIN, next(done.copy(access = everything.copy(deviceAdmin = false))))
        assertEquals(SetupStep.SERVICE, next(done.copy(serviceRunning = false)))
        assertEquals(SetupStep.WEB_FILTER, next(done.copy(webFilterWanted = true)))
        assertEquals(SetupStep.PROOF, next(done.copy(proofDone = false)))
        assertEquals(8, SetupPlan.of(done.copy(proofDone = false)).position)
    }

    @Test
    fun incomingCalls_areAskedAboutOnce() {
        val done = facts(everything.copy(phoneCalls = false), proof = true)
        assertEquals(SetupStep.CALLS, next(done))
        assertFalse("a no is accepted", SetupPlan.of(done.copy(refused = setOf(SetupStep.CALLS))).isVisible)
    }

    @Test
    fun theAnswersSurviveARestart_andAStoppedGuardAsksAgain() {
        SetupProgress.markTried(context, SetupStep.WATCHER)
        SetupProgress.setMakerDone(context)
        SetupProgress.setProofDone(context)
        val stored = context.getSharedPreferences("omni_setup_plan", Context.MODE_PRIVATE).all
        assertEquals(setOf("tried", "maker_done", "proof_done"), stored.keys)
        assertEquals(setOf(SetupStep.WATCHER), SetupProgress.tried(context))
        kotlinx.coroutines.runBlocking { ProtectionHeartbeat.report(context, ProtectionGap(1_000L, 900_000L)) }
        assertFalse(SetupProgress.isMakerDone(context) || SetupProgress.isProofDone(context))
        SetupProgress.onRestrictedPageOpened(context)
        assertEquals(emptySet<SetupStep>(), SetupProgress.tried(context))
    }

    @Test
    fun everyWayToAppInfoOpensTheWindow() {
        assertTrue(OwnerWindow.openAppInfo(context))
        assertTrue(OwnerWindow.isOpen())
        val started = shadowOf(context as android.app.Application).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started.action)
        val others = File("src/main/java").walkTopDown().filter { it.extension == "kt" && it.name != "SelfProtection.kt" }
            .filter { "ACTION_APPLICATION_DETAILS_SETTINGS" in it.readText() }.map { it.name }.toList()
        assertEquals(emptyList<String>(), others)
    }

    @Test
    fun theCardShowsOneStepAndMovesOn() {
        var plan by mutableStateOf(SetupPlan.of(facts(maker = "samsung", running = false)))
        val opened = mutableListOf<SetupStep>()
        val answered = mutableListOf<SetupStep>()
        compose.setContent { SetupPlanCard(plan, busy = false, problem = null, onStep = { opened += it }, onDone = { answered += it }) }
        compose.onNodeWithText("Setup • 1 of 9").assertExists()
        compose.onNodeWithText("Allow Usage Access").performClick()
        plan = SetupPlan.of(facts(everything, maker = "samsung"))
        compose.onNodeWithText("Setup • 8 of 9").assertExists()
        compose.onNodeWithText("I Did This").performClick()
        compose.runOnIdle {
            assertEquals(listOf(SetupStep.USAGE), opened)
            assertEquals(listOf(SetupStep.MAKER), answered)
        }
        plan = SetupPlan.of(facts(everything, maker = "samsung", makerDone = true, proof = true))
        compose.onNodeWithText("Setup", substring = true).assertDoesNotExist()
    }

    // G-22

    @Test
    fun advancedProtectionIsNamedAsTheReason_andNobodyIsAskedForTheWatcher() {
        val plan = SetupPlan.of(facts(everything.copy(watcher = false), sdk = 37, forbidden = true, proof = true))
        assertFalse(SetupStep.WATCHER in plan.steps)
        assertNull(plan.next)
        compose.setContent { SetupPlanCard(plan, busy = false, problem = null, onStep = {}, onDone = {}) }
        compose.onNodeWithText(AdvancedProtection.WHY_WATCHER_IS_OFF).assertExists()
        AdvancedProtection.readMode = { true }
        assertFalse("Android 16 has the mode, but leaves accessibility alone", AdvancedProtection.blocksWatcher(context, sdk = 36))
        assertTrue(AdvancedProtection.blocksWatcher(context, sdk = 37))
    }
}

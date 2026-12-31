package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.telemetry.firewall.FirewallConfig
import com.omnimonitor.app.telemetry.firewall.FirewallProblem
import com.omnimonitor.app.telemetry.firewall.FirewallState
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebFilterAndSprintTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val poolId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val secret = ByteArray(20) { (it + 1).toByte() }

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        runBlocking { GameLockoutCoordinator.ensureDefaultGamesPool(context) }
    }

    @After
    fun tearDown() = LocalFirewallVpnService.updateConfig(context) { FirewallConfig() }

    // ---- Web filter

    private fun alert(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(WebFilterWatch.NOTIF_ID)

    private fun events(type: String) = runBlocking { dao.getLockEventsBetween(0L, Long.MAX_VALUE).count { it.eventType == type } }

    private fun report(problem: FirewallProblem?) = runBlocking { WebFilterWatch.handle(context, problem) }

    private fun wantFilter() = LocalFirewallVpnService.updateConfig(context) {
        it.copy(enabled = true, gamingDomainPackEnabled = true, dnsSinkholeMode = true)
    }

    @Test
    fun aRevokedFilter_isReportedOnce_untilItWorksAgain() {
        wantFilter()
        report(FirewallProblem.REVOKED)
        assertEquals("Turn On Again", alert()!!.actions.single().title)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        report(FirewallProblem.REVOKED)
        assertNull(alert())
        assertEquals(1, events("VPN_REVOKED"))
        report(null)
        report(FirewallProblem.REVOKED)
        assertNotNull(alert())
        assertEquals(2, events("VPN_REVOKED"))
        report(null)
        assertNull("the message goes away with the problem", alert())
    }

    @Test
    fun whoeverSwitchedItOff_isNotAlarmed() {
        report(FirewallProblem.REVOKED)
        assertNull(alert())
        assertEquals(0, events("VPN_REVOKED"))
    }

    @Test
    fun privateDns_isNamedAsTheReason() {
        wantFilter()
        report(FirewallProblem.BYPASSED)
        assertTrue("Private DNS" in alert()!!.extras.getCharSequence(Notification.EXTRA_TEXT)!!)
        assertEquals(1, events("WEB_FILTER_BYPASSED"))
    }

    @Test
    fun theParentLearnsWhichProtectionIsOff() = runBlocking {
        val gap = ProtectionGap(1_800_000_000_000L, 1_800_000_000_000L, webFilterOnly = true)
        val token = ParentCommandEngine.signProtectionGap(secret, "PAIR", gap)
        assertEquals(gap, ParentCommandEngine.verifyProtectionGap(secret, token))
        assertNull(ParentCommandEngine.verifyProtectionGap(secret, token.replace("|WEB|", "|")))
        assertTrue("web filter" in gap.describe())
    }

    @Test
    fun readinessCountsTheFilterOnlyWhereItIsWanted() {
        val on = FirewallState(isActive = true, gamingDomainPackEnabled = true, dnsSinkholeMode = true)
        assertTrue(WebFilterWatch.isWanted(on) && WebFilterWatch.isWorking(on))
        assertFalse(WebFilterWatch.isWorking(on.copy(isActive = false)))
        assertFalse(WebFilterWatch.isWorking(on.copy(bypassedByPrivateDns = true)))
        assertFalse(WebFilterWatch.isWanted(on.copy(dnsSinkholeMode = false)))
    }

    // ---- A pass during a study sprint

    private fun sprintRuns(rule: String = poolId) = runBlocking { dao.getActiveTimers() }.any { it.timerType == "STUDY_SPRINT" && it.ruleId == rule }

    private fun startSprint() = runBlocking { GameLockoutCoordinator.startStudySprint(context, 45) }

    @Test
    fun aPassFromTheParent_endsTheSprint() = runBlocking {
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        startSprint()
        val token = ParentCommandEngine.signCommand(secret, ParentCommandType.GRANT_PASS, poolId, 15, 5L, now).toTokenString()
        val answer = GameLockoutCoordinator.applySignedParentCommand(context, token)
        assertTrue(answer, "Granted +15m" in answer)
        assertFalse(sprintRuns())
        assertTrue(dao.getActiveTimers().any { it.timerType == "PASS" })
    }

    @Test
    fun aPassOnThisPhone_andBreakGlass_endTheSprint_butNotTheOneOfAnotherRule() = runBlocking {
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        val other = LockTimerEntity(
            timerKey = "study_sprint:other", ruleId = "other", packageName = "*", userSerial = 0, timerType = "STUDY_SPRINT",
            startedAtUtc = now, expiresAtUtc = now + 3_600_000L, lastActiveElapsedMs = 0L, bootId = "t", active = true
        )
        dao.upsertRule(dao.getRule(poolId)!!.copy(ruleId = "other", name = "Other"))
        dao.upsertTimer(other)
        for (pass in listOf(
            TimedPassAndFriction.createTimedPass(poolId, 15, now, "t"), TimedPassAndFriction.createBreakGlassTimer(poolId, now, "t")
        )) {
            startSprint()
            assertTrue(sprintRuns())
            GrantsLedger.startPass(context, pass)
            assertFalse(pass.timerType, sprintRuns())
            assertTrue(sprintRuns("other"))
        }
    }
}

package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.omniguard.app.GuardServiceStarter
import com.omniguard.app.GuardSyncWorker
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FamilySyncTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val secret = ByteArray(20) { (it + 1).toByte() }
    private val mesh get() = AppDatabase.getInstance(context).meshDao()

    @Before
    fun setUp() {
        android.os.SystemClock.setCurrentTimeMillis(now)
        GameLockoutCoordinator.resetReconcilerForTest()
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))
    }

    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun command(seq: Long, type: ParentCommandType = ParentCommandType.LOCK_NOW, minutes: Int = 30) =
        ParentCommandEngine.signCommand(
            secret, type, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, minutes, seq, now
        ).toTokenString()

    private fun status(used: Int) = ParentCommandEngine.signChildStatus(
        secret, ParentCommandEngine.getPairId(context), used, 60, false, now + used
    ).toTokenString()

    private fun queue(token: String) = runBlocking { FamilyOutbox.enqueue(context, token, now) }
    private fun frame() = runBlocking { FamilyOutbox.nextFrame(context, now) }
    private fun receive(token: String) = runBlocking { FamilyInbox.receive(context, token) }
    private fun states() = runBlocking { mesh.observeRecentCommands(50).first() }.associate { it.payload to it.status }

    @Test
    fun commandAddedDuringASyncIsNotLost() = runBlocking {
        queue(command(1))
        val sent = frame()
        queue(command(2))
        FamilyOutbox.onReply(context, sent, emptyList())
        assertEquals(listOf(command(2)), frame())
        assertEquals(MeshOutboxEntity.DELIVERED, states()[command(1)])
    }

    @Test
    fun statusUpdatesNeverPushOutACommand() {
        queue(command(1))
        repeat(40) { queue(status(it)) }
        assertEquals(listOf(command(1), status(39)), frame())
        (2L..40L).forEach { queue(command(it)) }
        val first = frame()
        assertTrue(first.size < P2pSyncProtocol.MAX_TOKENS)
        assertEquals((1L..first.size).map { command(it) }, first)
        assertEquals(40, states().size)
    }

    @Test
    fun receiptsSayWhatHappenedToEachCommand() = runBlocking {
        queue(command(1))
        queue(command(2))
        val sent = frame()
        // A peer that sends receipts has not confirmed what it does not mention.
        val receipt = "${FamilyOutbox.ACK_PREFIX}${FamilyOutbox.tokenId(command(1))}:A"
        FamilyOutbox.onReply(context, sent, listOf(receipt))
        receive(receipt)
        assertEquals(listOf(command(2)), frame())
        receive("${FamilyOutbox.ACK_PREFIX}${FamilyOutbox.tokenId(command(2))}:R")
        assertEquals(mapOf(command(1) to MeshOutboxEntity.APPLIED, command(2) to MeshOutboxEntity.REFUSED), states())
        assertTrue(frame().isEmpty())
    }

    @Test
    fun receiverConfirmsRepeatsAndRefusesOvertakenCommands() {
        receive(command(5))
        receive(command(5))
        receive(command(4))
        val receipt = frame().single()
        assertTrue(receipt.startsWith(FamilyOutbox.ACK_PREFIX))
        val results = receipt.removePrefix(FamilyOutbox.ACK_PREFIX).split(',').toSet()
        assertEquals(setOf(FamilyOutbox.tokenId(command(5)) + ":A", FamilyOutbox.tokenId(command(4)) + ":R"), results)
        assertTrue(frame().isEmpty())
    }

    @Test
    fun commandArrivingManyTimesAtOnceAppliesOnce() = runBlocking {
        val token = command(7, ParentCommandType.GRANT_PASS, 15)
        List(30) { async(Dispatchers.IO) { FamilyInbox.receive(context, token) } }.awaitAll()
        val applied = AppDatabase.getInstance(context).lockDao().observeLockEvents(200).first()
            .count { it.eventType == "PARENT_COMMAND_APPLIED" }
        assertEquals(1, applied)
    }

    @Test
    fun timeRequestFromAnyConnectionReachesTheParent() {
        val request = ParentCommandEngine.signChildRequest(
            secret, ParentCommandEngine.getPairId(context), 20, "Homework done", 3L, now
        ).toTokenString()
        assertTrue(receive(request)!!.contains("+20m"))
        assertEquals(20, ParentCommandEngine.getPendingChildRequest(context)!!.requestedMinutes)
    }

    @Test
    fun remoteTokensCannotPairThisPhone() {
        val before = ParentCommandEngine.getPairedSecretBase32(context)
        receive("otpauth://totp/Omni?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP")
        assertEquals(before, ParentCommandEngine.getPairedSecretBase32(context))
        assertTrue(frame().single().endsWith(":R"))
    }

    @Test
    fun lastingSettingsWaitLongerThanPasses() {
        fun lifetime(type: ParentCommandType) = ParentCommandEngine.signCommand(secret, type, "r", 30, 1, now).expiresAtUtc - now
        assertEquals(24 * 60 * 60_000L, lifetime(ParentCommandType.SET_BUDGET))
        assertEquals(10 * 60_000L, lifetime(ParentCommandType.GRANT_PASS))
    }

    @Test
    fun relayPollContinuesWhereTheLastOneStopped() {
        assertEquals("12h", RemoteRelayClient.sinceParameter(0L))
        assertEquals(((now - 120_000L) / 1000L).toString(), RemoteRelayClient.sinceParameter(now))
    }

    @Test
    fun deliveryTextNamesTheCommandAndItsState() {
        queue(command(1, ParentCommandType.SET_BUDGET, 90))
        val row = runBlocking { mesh.observeRecentCommands(1).first() }.single()
        assertEquals("Daily limit 90 min: waiting for the other phone", describeDelivery(row, now))
        assertEquals("Daily limit 90 min: expired before it was delivered", describeDelivery(row, row.expiresAtUtc))
    }

    @Test
    @Config(sdk = [30])
    fun expeditedSyncHasANotificationOnOlderAndroid() = runBlocking {
        val worker = TestListenableWorkerBuilder<GuardSyncWorker>(context).build()
        assertNotNull(worker.getForegroundInfo().notification)
    }

    @Test
    @Config(sdk = [35])
    fun overlayPermissionAloneCannotRestartTheMonitorOnAndroid15() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(true)
        assertTrue(Settings.canDrawOverlays(context))
        assertFalse(GuardServiceStarter.ensureRunning(context))
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(shadowOf(manager).allNotifications.any { shadowOf(it).contentTitle.toString().contains("stopped") })
    }

    @Test
    @Config(sdk = [34])
    fun overlayPermissionIsEnoughBeforeAndroid15() {
        ShadowSettings.setCanDrawOverlays(true)
        assertTrue(GuardServiceStarter.ensureRunning(context))
    }
}

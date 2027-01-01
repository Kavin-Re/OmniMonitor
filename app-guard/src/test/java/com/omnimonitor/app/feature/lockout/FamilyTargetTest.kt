package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config

/** Two children of one pairing, commands out of order, and what the parent reads about each child. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FamilyTargetTest {
    @get:Rule(order = 0) val state = GuardStateRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val secret = ByteArray(20) { (it + 1).toByte() }
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val db get() = AppDatabase.getInstance(context)
    private val anna = "aaaa1111"
    private val ben = "bbbb2222"

    @Before
    fun setUp() {
        android.os.SystemClock.setCurrentTimeMillis(now)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        ParentCommandEngine.setPairId(context, "ABCD1234")
        ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))
    }

    private val prefs get() = context.getSharedPreferences("omnimonitor_parent_child", Context.MODE_PRIVATE)
    private fun row(tag: String) = ChildPhone("ABCD1234", tag).peerId
    private fun receive(token: String) = runBlocking { FamilyInbox.receive(context, token) }
    private fun queued() = runBlocking { db.meshDao().observeRecentCommands(50).first() }
    private fun statusOfRows() = queued().associate { it.targetPeerId to it.status }

    private fun <T> asChild(tag: String, block: () -> T): T {
        prefs.edit().putString("device_tag", tag).commit()
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        ParentCommandEngine.startNewPairing(context)
        runBlocking { db.meshDao().deleteKind(MeshOutboxEntity.KIND_ACK) } // What the parent owes is not on this phone.
        return block().also { ParentCommandEngine.setRole(context, DeviceRole.ADULT_PARENT) }
    }

    private fun receiptOfChild(tag: String, token: String): String = asChild(tag) {
        receive(token)
        runBlocking { FamilyOutbox.nextFrame(context, now) }.first { it.startsWith(FamilyOutbox.ACK_PREFIX) }
    }

    private fun report(tag: String, code: String = "OPEN", at: Long = now, until: Long = 0L) =
        receive(ParentCommandEngine.signChildStatus2(secret, row(tag), 20, 60, code, until, at).toTokenString())

    private fun oldReport(tag: String) =
        receive(ParentCommandEngine.signChildStatus(secret, row(tag), 20, 60, false, now).toTokenString())

    private fun give(tag: String?, type: ParentCommandType = ParentCommandType.GRANT_PASS, minutes: Int = 30) =
        runBlocking { FamilyCommands.enqueue(context, type, minutes, tag) }

    private fun passes() = runBlocking { db.lockDao().getActiveTimers().count { it.timerType == "PASS" } }

    @Test
    fun aPassForOneChildLeavesTheOtherAlone() {
        report(anna)
        report(ben)
        val token = (give(anna) as SentCommand.Queued).token
        assertTrue(token.startsWith("OMNI2|"))
        // The relay and a frame both hand it to the wrong child first.
        val receipt = receiptOfChild(ben, token)
        assertFalse("nothing to confirm: $receipt", receipt.contains(':'))
        assertEquals(0, passes())
        receive(receipt)
        assertEquals(mapOf(row(anna) to MeshOutboxEntity.QUEUED), statusOfRows())

        receive(receiptOfChild(anna, token))
        assertEquals(1, passes())
        assertEquals(mapOf(row(anna) to MeshOutboxEntity.APPLIED), statusOfRows())
    }

    @Test
    fun aWrongTargetDoesNotUseUpTheNumber() = asChild(ben) {
        fun token(target: String) =
            ParentCommandEngine.signCommand(secret, ParentCommandType.GRANT_PASS, pool, 15, 9L, now, targetTag = target).toTokenString()
        receive(token(anna))
        assertEquals(0L, ParentCommandEngine.getLastAcceptedChildSequence(context))
        receive(token(ben))
        assertEquals(1, passes())
        // The target is signed.
        val forged = ParentCommandEngine.verifyToken(secret, token(anna).replace(anna, ben), now, Long.MIN_VALUE, ben)
        assertEquals(CommandVerifyResult.Rejected("INVALID_SIGNATURE"), forged)
    }

    @Test
    fun allPhonesMeansOneReceiptFromEach() {
        report(anna)
        report(ben)
        val token = (give(null, ParentCommandType.LOCK_NOW, 0) as SentCommand.Queued).token
        assertEquals("sent once", 1, runBlocking { FamilyOutbox.nextFrame(context, now) }.count { it == token })
        receive(receiptOfChild(anna, token))
        assertEquals(mapOf(row(anna) to MeshOutboxEntity.APPLIED, row(ben) to MeshOutboxEntity.QUEUED), statusOfRows())
        receive(receiptOfChild(ben, token))
        assertEquals(setOf(MeshOutboxEntity.APPLIED), statusOfRows().values.toSet())
    }

    @Test
    fun anOlderAppNeverGetsAnUntargetedPassMeantForItAlone() {
        oldReport(anna)
        assertTrue("alone it still works", (give(anna) as SentCommand.Queued).token.startsWith("OMNI1|"))
        report(ben)
        assertEquals(SentCommand.Refused(FamilyCommands.UPDATE_FIRST), give(anna))
        assertTrue((give(ben) as SentCommand.Queued).token.startsWith("OMNI2|"))
        assertTrue("both can read it", (give(null) as SentCommand.Queued).token.startsWith("OMNI1|"))
    }

    @Test
    fun thePickerIsHiddenWithOneChildAndNamesAnOldApp() {
        var chosen: String? = "none"
        val children = listOf(
            KnownChild(anna, "Phone AAAA", true, row(anna)), KnownChild(ben, "Phone BBBB", false, row(ben))
        )
        var shown by mutableStateOf(children.take(1))
        compose.setContent { ChildPicker(shown, null) { chosen = it } }
        compose.onNodeWithText("All phones").assertDoesNotExist()
        shown = children
        compose.onNodeWithText("Phone BBBB").assertIsNotEnabled()
        compose.onNodeWithText("Phone BBBB: ${FamilyCommands.UPDATE_FIRST}").assertExists()
        compose.onNodeWithText("Phone AAAA").performClick()
        compose.runOnIdle { assertEquals(anna, chosen) }
    }

    @Test
    fun requestsAndGapsOfTwoChildrenAreKeptApart() {
        fun request(tag: String, minutes: Int, seq: Long) =
            ParentCommandEngine.signChildRequest(secret, row(tag), minutes, "Please", seq, now + seq).toTokenString()
        receive(request(anna, 10, 1))
        receive(request(ben, 20, 2))
        assertEquals(listOf(10, 20), ParentCommandEngine.getPendingChildRequests(context, now).map { it.requestedMinutes })
        ParentCommandEngine.clearPendingChildRequest(context, anna)
        assertEquals(listOf(20), ParentCommandEngine.getPendingChildRequests(context, now).map { it.requestedMinutes })
        assertEquals(emptyList<Any>(), ParentCommandEngine.getPendingChildRequests(context, now + 3 * 3_600_000L))

        fun gap(tag: String, from: Long) = receive(
            ParentCommandEngine.signProtectionGap(secret, row(tag), ProtectionGap(from, from + 600_000L))
        )
        assertNotNull(gap(anna, now - 1_000_000L))
        assertNotNull("an earlier gap of the other phone is news", gap(ben, now - 5_000_000L))
        assertNull(gap(ben, now - 5_000_000L))
    }

    // G-07

    private fun command(type: ParentCommandType, minutes: Int, seq: Long) =
        ParentCommandEngine.signCommand(secret, type, pool, minutes, seq, now).toTokenString()

    private suspend fun outcome(): String {
        val rule = db.lockDao().getRule(pool)!!
        val allowance = GrantsLedger.allowance(context, rule, now)
        return "enabled=${rule.enabled} budget=${rule.dailyBudgetMs / 60_000L} locked=${allowance.lockNow} pass=${passes() > 0}"
    }

    private fun <T> List<T>.orders(): List<List<T>> =
        if (size < 2) listOf(this) else flatMap { first -> (this - first).orders().map { listOf(first) + it } }

    @Test
    fun everyOrderOfThreeCommandsEndsTheSame() = runBlocking {
        val sets = listOf(
            listOf(ParentCommandType.SET_BUDGET, ParentCommandType.LOCK_NOW, ParentCommandType.GRANT_PASS),
            listOf(ParentCommandType.LOCK_NOW, ParentCommandType.SET_BUDGET, ParentCommandType.GRANT_PASS),
            listOf(ParentCommandType.UNLOCK_ALL, ParentCommandType.SET_BUDGET, ParentCommandType.LOCK_NOW),
            listOf(ParentCommandType.SET_BUDGET, ParentCommandType.LOCK_NOW, ParentCommandType.UNLOCK_ALL),
            listOf(ParentCommandType.GRANT_PASS, ParentCommandType.SET_BUDGET, ParentCommandType.LOCK_NOW)
        )
        for (types in sets) {
            val tokens = types.mapIndexed { i, type -> command(type, if (type == ParentCommandType.LOCK_NOW) 0 else 25, i + 1L) }
            val results = tokens.orders().map { order ->
                db.clearAllTablesBlocking()
                ParentCommandEngine.startNewPairing(context)
                GameLockoutCoordinator.ensureDefaultGamesPool(context)
                order.forEach { receive(it) }
                outcome()
            }
            assertEquals("$types", setOf(results.first()), results.toSet())
        }
    }

    private suspend fun AppDatabase.clearAllTablesBlocking() =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { clearAllTables() }

    @Test
    fun eachNumberCountsOnce_alsoAfterARestart() {
        fun take(seq: Long) = ParentCommandEngine.isNewSequence(context, seq).also { if (it) ParentCommandEngine.acceptSequence(context, seq) }
        assertTrue(take(100))
        assertTrue(take(98))
        assertFalse(take(98))
        assertTrue(take(99))
        assertFalse(take(100))
        assertTrue("the last one inside the window", take(37))
        assertFalse("below the window", take(36))
        assertTrue(take(300))
        assertFalse(take(100))
        assertTrue(take(299))
        // An update from a version that stored only the highest number refuses everything before it.
        prefs.edit().remove("child_seq_window").commit()
        assertFalse(take(298))
        assertTrue(take(301))
    }

    @Test
    fun theParentReadsThatALateCommandWasNotNeeded() = runBlocking {
        val late = command(ParentCommandType.LOCK_NOW, 0, 1)
        FamilyOutbox.enqueue(context, late, now)
        val receipts = asChild(anna) {
            receive(command(ParentCommandType.UNLOCK_ALL, 0, 2))
            receive(late)
            receive(late)
            runBlocking { FamilyOutbox.nextFrame(context, now) }.first()
        }
        receive(receipts)
        val row = queued().single()
        assertEquals(MeshOutboxEntity.SUPERSEDED, row.status)
        assertEquals("Lock now: not needed, a newer command came first", describeDelivery(row, now))
    }

    // G-09

    private suspend fun reportsInQueue() = db.meshDao().getPendingOutbox(now + 600_000L).filter { it.kind == MeshOutboxEntity.KIND_STATUS }
        .map { ParentCommandEngine.verifyChildStatus2(secret, it.payload, now + 600_000L)!! }

    private fun managedChild(block: suspend () -> Unit) = runBlocking {
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context).copy(enabled = true, dailyBudgetMs = 60 * 60_000L)
        db.lockDao().upsertRule(rule)
        block()
    }

    @Test
    fun theReportNamesAPassALockAndExtraTime() = managedChild {
        val rule = db.lockDao().getRule(pool)!!
        ChildStatusPublisher.onChange(context)
        assertEquals("OPEN" to 60, reportsInQueue().single().let { it.code to it.allowedMinutes })
        GrantsLedger.lockNow(context, rule, 0, now, "parent")
        ChildStatusPublisher.onChange(context)
        assertEquals("LOCKED", reportsInQueue().single().code)
        GrantsLedger.startPass(context, TimedPassAndFriction.createTimedPass(pool, 15, now, "test"))
        ChildStatusPublisher.onChange(context)
        val pass = reportsInQueue().single()
        assertEquals("PASS", pass.code)
        assertTrue(pass.untilUtc in now + 14 * 60_000L..now + 16 * 60_000L)
    }

    @Test
    fun tenChangesOfflineSendOneMessage_andTheSameStateSendsNone() = managedChild {
        val rule = db.lockDao().getRule(pool)!!
        repeat(10) {
            db.lockDao().upsertRule(rule.copy(dailyBudgetMs = (30L + it) * 60_000L))
            ChildStatusPublisher.onChange(context)
        }
        assertEquals(listOf(39), reportsInQueue().map { it.allowedMinutes })
        runBlocking { db.meshDao().deleteKind(MeshOutboxEntity.KIND_STATUS) }
        ChildStatusPublisher.onChange(context)
        assertEquals(0, reportsInQueue().size)
        // While a game is open, the minutes go out every five minutes.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(5))
        ChildStatusPublisher.onChange(context)
        assertEquals(1, reportsInQueue().size)
    }

    @Test
    fun nightQuietIsNotReportedAsUsedUp() = managedChild {
        val minute = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.of(GuardZone.id(context))).let { it.hour * 60 + it.minute }
        GameLockoutCoordinator.setSleepWindow(context, (minute + 1380) % 1440, (minute + 60) % 1440)
        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", true)
        ChildStatusPublisher.onChange(context)
        val report = reportsInQueue().single()
        assertEquals("NIGHT" to now + 60 * 60_000L, report.code to report.untilUtc)
    }

    @Test
    fun aTickAloneReportsToAFamilyThatUsesOnlyTheRelay() = managedChild {
        db.lockDao().upsertMember(com.omnimonitor.app.core.database.entity.LockRuleMemberEntity(pool, "com.chess", 0, null, "TEST", false))
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(1, reportsInQueue().size)
    }

    @Test
    fun excludedAppsAreNotListedAsLimited() = managedChild {
        for ((pkg, excluded) in listOf("com.chess" to false, "com.bank" to true)) {
            db.lockDao().upsertMember(
                com.omnimonitor.app.core.database.entity.LockRuleMemberEntity(pool, pkg, 0, null, "TEST", excluded)
            )
        }
        ChildStatusPublisher.publishNow(context)
        val apps = db.meshDao().getPendingOutbox(now).single { it.kind == MeshOutboxEntity.KIND_APPS }
        assertEquals("com.chess", ParentCommandEngine.verifyRestrictedApps(secret, apps.payload, now)!!.appsCsv)
    }

    @Test
    fun theParentReadsTheReasonAndOldAppsStillWork() {
        report(anna, "PASS", until = now + 15 * 60_000L)
        val clock = GuardStatusResolver.formatUntilClock(now + 15 * 60_000L)
        assertEquals("20m / 60m used • Pass active until $clock", ChildReports.all(context).single().summary)
        oldReport(ben)
        assertEquals("20m / 60m used • Active", ChildReports.all(context).single { it.tag == ben }.summary)
        report(anna, "SOMETHING_NEW", at = now + 1_000L)
        assertEquals("20m / 60m used • Active", ChildReports.all(context).single { it.tag == anna }.summary)
    }
}

package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LockStateReconcilerTest {
    @get:Rule
    val state = GuardStateRule()

    private lateinit var db: AppDatabase
    private lateinit var dao: LockDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        dao = db.lockDao()
    }

    @After
    fun tearDown() = db.close()

    private class FakeReleaser(var available: Boolean = true, var succeeds: Boolean = true) : SuspensionReleaser {
        val calls = mutableListOf<String>()
        override fun isAvailable() = available
        override suspend fun unsuspend(packageName: String, userSerial: Int): Boolean {
            calls += packageName
            return succeeds
        }
    }

    private fun suspended(pkg: String) = LockSuspensionEntity(
        packageName = pkg, userSerial = 0, ruleId = "r", suspendedAtUtc = 1L,
        priorFlagSuspended = false, restoredAtUtc = null, status = "SUSPENDED"
    )

    private fun input(usedMs: Long, graceUsed: Boolean = true, exempt: Set<String> = emptySet(), pass: Boolean = false) =
        RuleLockInput(
            ruleId = "r", members = setOf("com.game.a", "com.game.b"), exemptMembers = exempt,
            usedMs = usedMs, effectiveBudgetMs = 60_000L, saveGraceUsed = graceUsed, hasActivePass = pass,
            studySprintActive = false, cooldownActive = false, scheduledLock = false
        )

    @Test
    fun budgetUsedUp_locksEveryMemberWithoutAnyForegroundApp() {
        val desired = LockStateEngine.computeDesired(listOf(input(usedMs = 60_000L)))
        assertEquals(setOf("com.game.a", "com.game.b"), desired.packages)
        assertEquals("r", desired.ruleByPackage["com.game.a"])
    }

    @Test
    fun nextCycle_pass_andSaveGrace_leaveNothingLocked() {
        assertTrue(LockStateEngine.computeDesired(listOf(input(usedMs = 0L))).packages.isEmpty())
        assertTrue(LockStateEngine.computeDesired(listOf(input(usedMs = 90_000L, pass = true))).packages.isEmpty())
        assertTrue(LockStateEngine.computeDesired(listOf(input(usedMs = 60_000L, graceUsed = false))).packages.isEmpty())
    }

    @Test
    fun exemptMembersStayOpen_unlessTheTickJustLockedThem() {
        val inputs = listOf(input(usedMs = 60_000L, exempt = setOf("com.game.b")))
        assertEquals(setOf("com.game.a"), LockStateEngine.computeDesired(inputs).packages)
        val enforced = LockStateEngine.computeDesired(inputs, enforcedThisTick = mapOf("com.game.b" to "r"))
        assertEquals(setOf("com.game.a", "com.game.b"), enforced.packages)
    }

    @Test
    fun reconcile_releasesOnlyWhatPolicyNoLongerLocks() = runBlocking {
        dao.upsertSuspension(suspended("com.game.a"))
        dao.upsertSuspension(suspended("com.game.b"))
        val releaser = FakeReleaser()
        val released = SuspensionReconciler(releaser).reconcile(dao, setOf("com.game.b"), 10L, 10L)
        assertEquals(setOf("com.game.a"), released)
        assertEquals(listOf("com.game.b"), dao.getActiveSuspensions().map { it.packageName })
    }

    @Test
    fun executorAway_keepsTheRow_andReleasesOnceWhenItReturns() = runBlocking {
        dao.upsertSuspension(suspended("com.game.a"))
        val releaser = FakeReleaser(available = false)
        val reconciler = SuspensionReconciler(releaser)
        repeat(3) { reconciler.reconcile(dao, emptySet(), 10L, it * 1_000L) }
        assertEquals(1, dao.getActiveSuspensions().size)
        assertTrue(releaser.calls.isEmpty())

        releaser.available = true
        repeat(3) { reconciler.reconcile(dao, emptySet(), 10L, 4_000L + it * 1_000L) }
        assertEquals(listOf("com.game.a"), releaser.calls)
        assertTrue(dao.getActiveSuspensions().isEmpty())
    }

    @Test
    fun failedRelease_keepsTheRow_andBacksOff() = runBlocking {
        dao.upsertSuspension(suspended("com.game.a"))
        val releaser = FakeReleaser(succeeds = false)
        val reconciler = SuspensionReconciler(releaser)
        reconciler.reconcile(dao, emptySet(), 10L, 0L)
        reconciler.reconcile(dao, emptySet(), 10L, SuspensionReconciler.BASE_RETRY_MS - 1)
        assertEquals(1, releaser.calls.size)
        reconciler.reconcile(dao, emptySet(), 10L, SuspensionReconciler.BASE_RETRY_MS)
        assertEquals(2, releaser.calls.size)
        assertEquals(1, dao.getActiveSuspensions().size)
        // "Unlock all" does not wait.
        releaser.succeeds = true
        reconciler.reconcile(dao, emptySet(), 10L, SuspensionReconciler.BASE_RETRY_MS + 1, ignoreBackoff = true)
        assertTrue(dao.getActiveSuspensions().isEmpty())
    }

    @Test
    fun uninstalledApp_closesTheRowWithoutACommand() = runBlocking {
        dao.upsertSuspension(suspended("com.game.a"))
        val releaser = FakeReleaser(available = false)
        SuspensionReconciler(releaser, isInstalled = { false }).reconcile(dao, emptySet(), 10L, 0L)
        assertTrue(dao.getActiveSuspensions().isEmpty())
        assertTrue(releaser.calls.isEmpty())
    }

    @Test
    fun repeatedPipLock_restoresTheModeFromBeforeTheFirstLock() = runBlocking {
        val commands = mutableListOf<String>()
        val executor = ShellCommandExecutor { commands += it; 0 to "" }
        LockoutEnforcer.ignorePipWithJournal(dao, "com.game.a", uid = 10_100, priorMode = 0, executor = executor)
        // Second lock: Android now reports our own "ignore" as the current mode.
        LockoutEnforcer.ignorePipWithJournal(dao, "com.game.a", uid = 10_100, priorMode = 1, executor = executor)
        SuspensionReconciler(FakeReleaser()).restorePip(dao, emptySet(), executor, { true }, 0L)
        assertEquals("cmd appops set --uid 10100 PICTURE_IN_PICTURE allow", commands.last())
        assertTrue(dao.getActivePipJournals().isEmpty())
    }

    @Test
    fun secondSuspendAttemptThatFails_keepsTheActiveRow() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        LockoutEnforcer.suspendPackageWithJournal(context, dao, "r", "com.game.a", 0, "t") { 0 to "" }
        val second = LockoutEnforcer.suspendPackageWithJournal(context, dao, "r", "com.game.a", 0, "t") { 1 to "no binder" }
        assertFalse(second)
        assertEquals(listOf("com.game.a"), dao.getActiveSuspensions().map { it.packageName })
        assertFalse(dao.getActiveSuspensions().single().priorFlagSuspended)
    }
}

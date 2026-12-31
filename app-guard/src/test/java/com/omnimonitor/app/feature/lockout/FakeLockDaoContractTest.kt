package com.omnimonitor.app.feature.lockout

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.database.entity.TotpRecoveryCodeEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The same steps must give the same answers from the fake and from the real queries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FakeLockDaoContractTest {
    private fun rule(id: String, name: String, enabled: Boolean) =
        LockRuleEntity(id, name, true, 60_000L, 0L, 0, 0L, "UTC", 4, false, enabled, false, 1L)

    private fun usage(rule: String, cycle: String, pkg: String = "*", ms: Long = 1L) =
        LockPoolUsageEntity(rule, cycle, pkg, -1, ms, false, 1L)

    private fun event(at: Long, type: String) = LockEventEntity(0, at, at, "b", "r", null, null, type, "", null)

    private suspend fun answers(dao: LockDao): Map<String, Any?> {
        dao.upsertRule(rule("r", "Zebra", true))
        dao.upsertRule(rule("s", "Apple", true))
        dao.upsertRule(rule("s", "Apple", false))
        dao.upsertRule(rule("gone", "Gone", true))
        dao.upsertMember(LockRuleMemberEntity("r", "a", 0, null, "AUTO", false))
        dao.upsertMember(LockRuleMemberEntity("r", "a", 0, "sig", "MANUAL", true))
        dao.upsertMember(LockRuleMemberEntity("r", "b", 0, null, "GUEST", false))
        dao.upsertMember(LockRuleMemberEntity("s", "a", 0, null, "MANUAL", false))
        dao.upsertMember(LockRuleMemberEntity("s", "c", 0, null, "MANUAL", false))
        dao.upsertMember(LockRuleMemberEntity("gone", "a", 0, null, "MANUAL", false))
        dao.deleteMembersBySources(listOf("GUEST"))
        dao.deleteMember("s", "c", 0)
        dao.deleteCustomRuleWithMembers("gone")
        for (day in 1..9) dao.upsertPoolUsage(usage("r", "2026-12-0$day", ms = day.toLong()))
        dao.upsertPoolUsage(usage("r", "2026-12-09", "a", 5L))
        dao.upsertPoolUsage(usage("r", "2026-12-09", ms = 90L))
        for (at in listOf(10L, 30L, 20L)) {
            dao.insertUsageJournal(LockUsageJournalEntity(0, "r", "c", "a", 0, "b", 0, 1, 1, "TICK", at))
            dao.insertLockEvent(event(at, "E$at"))
        }
        dao.pruneOldUsageJournal(20L)
        dao.pruneOldLockEvents(20L)
        dao.upsertTimer(LockTimerEntity("p", "r", "*", 0, "PASS", 1L, 9L, 1L, "b", true))
        dao.upsertTimer(LockTimerEntity("q", "r", "*", 0, "PASS", 1L, 9L, 1L, "b", true))
        dao.deactivateTimer("q")
        dao.deactivateTimer("missing")
        dao.upsertSuspension(LockSuspensionEntity("a", 0, "r", 1L, false, null, "SUSPENDED"))
        dao.upsertSuspension(LockSuspensionEntity("a", 10, "r", 1L, false, null, "SUSPENDED"))
        dao.upsertSuspension(LockSuspensionEntity("b", 0, "r", 1L, false, null, "FAILED"))
        dao.markSuspensionRestored("a", 10, 5L)
        dao.upsertPipJournal(PipAppOpJournalEntity("a", 1, 0, 1L, null, true))
        dao.upsertPipJournal(PipAppOpJournalEntity("b", 2, 0, 1L, null, true))
        dao.markPipRestored("b", 2, 5L)
        dao.upsertTotpConfig(TotpConfigEntity(1, true, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L))
        dao.insertRecoveryCodes(listOf(TotpRecoveryCodeEntity(0, "old", "s", false, null, 1L)))
        dao.replaceRecoveryCodes(
            listOf(TotpRecoveryCodeEntity(7, "x", "s", false, null, 1L), TotpRecoveryCodeEntity(8, "y", "s", false, null, 1L))
        )
        dao.markRecoveryCodeUsed(7, 5L)
        return mapOf(
            "rules" to dao.observeRules().first(),
            "enabled" to dao.getEnabledRules(),
            "missing rule" to dao.getRule("gone"),
            "members r" to dao.getMembersForRule("r").toSet(),
            "members of a" to dao.getMembersByPackage("a", 0).toSet(),
            "usage" to dao.getPoolUsage("r", "2026-12-09"),
            "recent" to dao.getRecentPoolUsages("r"),
            "cycle" to dao.observeCycleUsage("2026-12-09").first().toSet(),
            "journal" to dao.getUsageJournal("r", "c").map { it.recordedAtUtc },
            "by minute" to dao.getUsageByMinute("r", "c").map { it.copy(id = 0) },
            "events" to dao.observeLockEvents(1).first().map { it.eventType },
            "events between" to dao.getLockEventsBetween(20L, 30L).map { it.eventType },
            "timers" to dao.getActiveTimers(),
            "stopped timer" to dao.getTimer("q"),
            "suspensions" to dao.getActiveSuspensions(),
            "pip" to dao.getActivePipJournals(),
            "totp" to dao.getTotpConfig(),
            "codes" to dao.getUnusedRecoveryCodes()
        )
    }

    @Test
    fun fakeAnswersLikeRoom() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val real = answers(db.lockDao())
            val fake = answers(FakeLockDao())
            for ((query, expected) in real) assertEquals(query, expected, fake[query])
        } finally {
            db.close()
        }
    }

    @Test
    fun aSuspendedAndPipLockedApp_isReleasedThroughTheFake() = runBlocking {
        val dao = FakeLockDao()
        val commands = mutableListOf<String>()
        val executor = ShellCommandExecutor { commands += it; 0 to "" }
        dao.upsertSuspension(LockSuspensionEntity("a", 0, "r", 1L, false, null, "SUSPENDED"))
        LockoutEnforcer.ignorePipWithJournal(dao, "a", uid = 10_100, priorMode = 0, executor = executor)
        val reconciler = SuspensionReconciler(object : SuspensionReleaser {
            override fun isAvailable() = true
            override suspend fun unsuspend(packageName: String, userSerial: Int) = true
        })
        assertEquals(setOf("a"), reconciler.reconcile(dao, emptySet(), 10L, 0L))
        reconciler.restorePip(dao, emptySet(), executor, { true }, 0L)
        assertTrue(dao.getActiveSuspensions().isEmpty())
        assertTrue(dao.getActivePipJournals().isEmpty())
        assertEquals("cmd appops set --uid 10100 PICTURE_IN_PICTURE allow", commands.last())
    }
}

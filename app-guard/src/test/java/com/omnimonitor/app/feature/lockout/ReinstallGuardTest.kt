package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReinstallGuardTest {
    @Test
    fun reinstallWhileLocked_preservesPoolUsageAndLogsRelockEvent() = runBlocking {
        val dao = FakeLockDao()
        dao.upsertRule(LockRuleEntity("games", "Games", true, 3_600_000L, 0L, 0, 0L, "UTC", 4, false, true, false, 1000L))
        dao.upsertMember(LockRuleMemberEntity("games", "com.game.locked", 0, "abc123", "CATEGORY_GAME", false))
        dao.upsertPoolUsage(LockPoolUsageEntity("games", "2026-12-24_H4_UTC", "*", -1, 3_600_000L, true, 2000L))

        val decision = ReinstallGuard.handlePackageReinstalled(
            dao = dao,
            identity = PackageIdentityKey(0, "com.game.locked", "abc123"),
            bootId = "boot-1",
            elapsedRealtimeProvider = { 5000L },
            cycleKeyProvider = { "2026-12-24_H4_UTC" }
        )
        assertTrue(decision.shouldRelock)
        assertFalse(decision.signerChanged)
        assertEquals(1, dao.events.size)
        assertEquals("REINSTALLED_WHILE_LOCKED", dao.events[0].eventType)
    }
}

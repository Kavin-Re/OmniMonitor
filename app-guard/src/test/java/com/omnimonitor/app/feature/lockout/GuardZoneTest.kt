package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockGrantEntity
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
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
class GuardZoneTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val home = ZoneId.of("Asia/Kolkata")
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID

    private fun at(day: Int, hour: Int, minute: Int = 0, zone: ZoneId = home) =
        LocalDateTime.of(2027, 1, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private suspend fun rule(): LockRuleEntity = dao.getRule(pool)!!
    private suspend fun key(utc: Long) = rule().let { LockPolicyEngine.computeCycleKey(utc, it.zoneId, it.resetHour) }
    private suspend fun left(utc: Long): Long {
        val allowance = GrantsLedger.allowance(context, rule(), utc)
        return allowance.remainingMs(dao.getPoolUsage(pool, allowance.cycleKey)?.usedMs ?: 0L) / 60_000L
    }

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(at(15, 12))
        dao.upsertRule(
            GameLockoutCoordinator.ensureDefaultGamesPool(context).copy(enabled = true, dailyBudgetMs = 60 * 60_000L, zoneId = home.id)
        )
        GuardZone.reconcile(context, at(15, 12))
    }

    private suspend fun use(minutes: Long, utc: Long) =
        dao.upsertPoolUsage(LockPoolUsageEntity(pool, key(utc), "*", -1, minutes * 60_000L, false, utc))

    @Test
    fun oneZoneForLimitsAndSchedules() = runBlocking {
        assertEquals(home.id, GuardZone.id(context))
        assertEquals(home.id, GameLockoutCoordinator.sleepSchedule.zoneId)
        assertEquals(home.id, GameLockoutCoordinator.studySchedule.zoneId)
        assertEquals(home.id, GameLockoutCoordinator.createCustomRule(context, "Chess", 20).zoneId)
    }

    @Test
    fun withoutAnAnswerNothingChanges() = runBlocking {
        val berlin = ZoneId.of("Europe/Berlin")
        assertEquals(berlin, GuardZone.question(context, berlin))
        val before = key(at(20, 12))
        GuardZone.reconcile(context, at(20, 12))
        assertEquals(before, key(at(20, 12)))
        GuardZone.keep(context, berlin)
        assertEquals("asked once", null, GuardZone.question(context, berlin))
        assertEquals("another journey is a new question", ZoneId.of("Asia/Tokyo"), GuardZone.question(context, ZoneId.of("Asia/Tokyo")))
        assertEquals("another name for the same clock is no question", null, GuardZone.question(context, ZoneId.of("Asia/Calcutta")))
    }

    @Test
    fun withAYesTheDayChangesOnlyAtTheNextReset() = runBlocking {
        val tokyo = ZoneId.of("Asia/Tokyo")
        use(50, at(15, 12))
        GuardZone.use(context, tokyo, at(15, 12))
        assertEquals(null, GuardZone.question(context, tokyo))
        GuardZone.reconcile(context, at(16, 3, 59))
        assertEquals("2027-01-15_H4_Asia/Kolkata", key(at(16, 3, 59)))
        assertEquals(10L, left(at(16, 3, 59)))
        GuardZone.reconcile(context, at(16, 4))
        assertEquals("2027-01-16_H4_Asia/Tokyo", key(at(16, 4)))
        assertEquals(60L, left(at(16, 4)))
        assertEquals(tokyo.id, GameLockoutCoordinator.sleepSchedule.zoneId)
        assertEquals(null, GuardZone.planned(context))
    }

    /** 04:00 in India is 22:30 in London, so a fresh day there would end five and a half hours later. */
    @Test
    fun flyingWestGivesNoSecondBudgetAfterAFewHours() = runBlocking {
        val london = ZoneId.of("Europe/London")
        use(60, at(15, 12))
        AppDatabase.getInstance(context).grantDao().upsert(
            LockGrantEntity("debt", pool, "TEST", 5, "2027-01-16_H4_Asia/Kolkata", at(16, 4), at(17, 4), "test")
        )
        GuardZone.use(context, london, at(15, 12))
        GuardZone.reconcile(context, at(16, 9)) // The phone was off at the reset.
        assertEquals("2027-01-15_H4_Europe/London", key(at(16, 4)))
        assertEquals(0L, left(at(16, 9)))
        assertEquals(60L, left(at(16, 4, zone = london)))
        val debt = AppDatabase.getInstance(context).grantDao().get("debt")!!
        assertEquals("2027-01-16_H4_Europe/London" to at(17, 4, zone = london), debt.cycleKey to debt.expiresAtUtc)
    }

    @Test
    fun aDayWithAClockChangeStaysOneDay() {
        val berlin = ZoneId.of("Europe/Berlin")
        for (date in listOf(java.time.LocalDate.of(2027, 3, 28), java.time.LocalDate.of(2027, 10, 31))) {
            val start = date.atTime(4, 0).atZone(berlin).minusDays(1).toInstant().toEpochMilli()
            val end = LockPolicyEngine.nextResetUtcMs(start, berlin.id, 4)
            val keys = (start until end step 15 * 60_000L).map { LockPolicyEngine.computeCycleKey(it, berlin.id, 4) }.toSet()
            assertEquals(1, keys.size)
            assertTrue(LockPolicyEngine.computeCycleKey(end, berlin.id, 4) !in keys)
        }
    }

    @Test
    fun rulesFromBeforeShareTheZoneOfTheMainPool() = runBlocking {
        GuardZone.forget(context)
        val custom = GameLockoutCoordinator.createCustomRule(context, "Chess", 20)
        dao.upsertRule(custom.copy(zoneId = "America/New_York"))
        GuardZone.reconcile(context, at(15, 12))
        assertEquals(setOf(home.id), dao.getAllRules().map { it.zoneId }.toSet())
        assertFalse(GuardZone.question(context, home) != null)
    }
}

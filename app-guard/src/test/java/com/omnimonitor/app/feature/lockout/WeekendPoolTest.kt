package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.GuardWidgetProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WeekendPoolTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()
    private val zone = ZoneId.of("Asia/Kolkata")
    private lateinit var rule: LockRuleEntity

    /** January 2027: the 15th is a Friday. */
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        LocalDateTime.of(2027, 1, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(at(15, 12))
        rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            .copy(enabled = true, weekendOnly = true, dailyBudgetMs = 60 * 60_000L, zoneId = zone.id)
        dao.upsertRule(rule)
    }

    private suspend fun minutes(utc: Long) = GrantsLedger.allowance(context, rule, utc).effectiveBudgetMs / 60_000L

    private suspend fun status(utc: Long, usedMin: Int = 0): GuardStatus {
        val allowance = GrantsLedger.allowance(context, rule, utc)
        val usage = LockPoolUsageEntity(rule.ruleId, allowance.cycleKey, "*", -1, usedMin * 60_000L, false, utc)
        return GuardStatusResolver.resolve(
            rule, allowance, usage.usedMs, emptyList(), emptyList(), isParentMode = false, parentModeUntilUtc = null, nowUtc = utc, usage = usage
        )
    }

    @Test
    fun fridayToMonday_changesAtTheDailyReset() = runBlocking {
        assertEquals(0L, minutes(at(15, 23, 59)))
        assertEquals("Saturday before the reset is still Friday", 0L, minutes(at(16, 3, 59)))
        assertEquals(45L, minutes(at(16, 4)))
        assertEquals(45L, minutes(at(17, 3, 59)))
        assertEquals(90L, minutes(at(17, 4)))
        assertEquals(90L, minutes(at(18, 3, 59)))
        assertEquals(0L, minutes(at(18, 4)))
        for (weekday in 18..22) assertEquals(0L, minutes(at(weekday, 12)))
        rule = rule.copy(weekendOnly = false)
        assertEquals("the daily limit is back unchanged", 60L, minutes(at(18, 12)))
    }

    @Test
    fun aWeekdayPlansNoPlay_hasNoTimeToSave_andNamesTheNextSaturday() = runBlocking {
        val monday = at(18, 12)
        assertEquals(GuardStatus.Exhausted(at(23, 4), nonePlanned = true), status(monday))
        assertEquals("No play time is planned", status(monday).headline())
        val why = LockExplanation.load(context, rule.ruleId, monday)!!
        assertEquals("No play time is planned" to at(23, 4), why.cause to why.untilUtc)
        assertFalse(SaveGrace.isLeft(null, GrantsLedger.allowance(context, rule, monday).effectiveBudgetMs))
        // Friday opens on the next day, and a used up Sunday only six days later.
        assertEquals(at(16, 4), status(at(15, 12)).untilUtc)
        assertEquals(GuardStatus.Exhausted(at(23, 4)), status(at(17, 12), usedMin = 95))
        assertEquals(GuardStatus.Available(45 * 60_000L), status(at(16, 12)))
        assertEquals(GuardStatus.SaveGrace(60_000L), status(at(16, 12), usedMin = 46))
    }

    @Test
    fun theWidgetSaysItToo() = runBlocking {
        assertEquals("No play time is planned", GuardWidgetProvider.load(context).status)
    }

    @Test
    fun nobodyBorrowsIntoOrOutOfADayWithoutPlay() = runBlocking {
        assertFalse(GrantsLedger.borrowFromTomorrow(context, rule, 15, at(15, 12)))
        assertFalse(GrantsLedger.borrowFromTomorrow(context, rule, 15, at(17, 12)))
        assertTrue(GrantsLedger.borrowFromTomorrow(context, rule, 15, at(16, 12)))
        assertEquals(60L to 75L, minutes(at(16, 12)) to minutes(at(17, 12)))
    }

    @Test
    fun aParentsExtraTimeStillCounts() = runBlocking {
        GrantsLedger.addEarnedTime(context, rule, 20, at(18, 12), "test")
        assertEquals(20L, minutes(at(18, 12)))
        assertEquals(0L, minutes(at(19, 12)))
    }

    @Test
    fun theStreakComparesEachDayWithItsOwnPlan() {
        fun day(d: Int, used: Long) = LockPoolUsageEntity(rule.ruleId, "2027-01-${d}_H4_Asia/Kolkata", "*", -1, used, false, 1L)
        // Sunday 80 of 90 and Saturday 40 of 45; on Friday a tap on a closed game.
        val streak = FocusStreakTracker.compute(
            listOf(day(17, 80 * 60_000L), day(16, 40 * 60_000L), day(15, 3_000L)), "2027-01-18_H4_Asia/Kolkata"
        ) { WeekendPool.plannedBudgetMs(rule, it) }
        assertEquals(FocusStreakSummary(3, 15L), streak)
    }

    @Test
    fun aBackupKeepsIt_andAnOlderBackupStillLoads() {
        val line = LockRuleBackup.exportRules(listOf(rule))
        assertEquals(rule, LockRuleBackup.parseRules(line).single())
        assertFalse(LockRuleBackup.parseRules(line.substringBeforeLast("|")).single().weekendOnly)
        assertTrue(LockRuleBackup.authorizeImport(listOf(rule.copy(weekendOnly = false)), line, authGranted = false) is PolicyMutationResult.Denied)
    }

    @Test
    fun aRuleWithoutAnyPlayNeverOpens() {
        assertNull(WeekendPool.nextPlayUtcMs(rule.copy(weekendOnly = false, dailyBudgetMs = 0L), at(18, 12)))
    }
}

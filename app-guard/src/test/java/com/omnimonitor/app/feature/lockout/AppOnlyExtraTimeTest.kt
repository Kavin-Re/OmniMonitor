package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppOnlyExtraTimeTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun appScopedPassUnlocksOnlyTargetAppWithoutAddingToPoolBudget() = runBlocking {
        val dao = db.lockDao()
        val grantDao = db.grantDao()
        val nowUtc = 1_700_000_000_000L
        val rule = LockRuleEntity(
            ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID,
            name = "Games",
            isPoolRule = true,
            dailyBudgetMs = 60 * 60_000L,
            maxSessionMs = 0L,
            cooldownMinutes = 0,
            gapForgivenessMs = 240_000L,
            zoneId = "UTC",
            resetHour = 4,
            rolloverEnabled = false,
            enabled = true,
            strictMode = false,
            updatedAtUtc = nowUtc
        )
        dao.upsertRule(rule)
        dao.upsertMember(
            LockRuleMemberEntity(
                ruleId = rule.ruleId,
                packageName = "com.google.android.youtube",
                userSerial = 0,
                signerSha256 = null,
                source = "test",
                excluded = false
            )
        )
        dao.upsertMember(
            LockRuleMemberEntity(
                ruleId = rule.ruleId,
                packageName = "com.example.game",
                userSerial = 0,
                signerSha256 = null,
                source = "test",
                excluded = false
            )
        )
        val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
        dao.upsertPoolUsage(
            LockPoolUsageEntity(
                ruleId = rule.ruleId,
                cycleKey = cycleKey,
                packageName = "__POOL__",
                userSerial = 0,
                usedMs = 60 * 60_000L,
                saveGraceUsed = false,
                lastUpdatedUtc = nowUtc
            )
        )

        val timer = TimedPassAndFriction.createAppScopedPass(
            ruleId = rule.ruleId,
            packageName = "com.google.android.youtube",
            durationMinutes = 15,
            nowUtcMs = nowUtc,
            bootId = "test"
        )
        grantDao.startPass(timer, GrantsLedger.TYPE_LOCK_NOW)

        // Pool allowance stays at 0m remaining (games stay locked)
        val allowance = GrantsLedger.resolve(rule, cycleKey, grantDao.getLive(rule.ruleId, nowUtc))
        assertEquals(0L, allowance.remainingMs(60 * 60_000L))

        // Active timer is scoped strictly to YouTube, not the pool or games
        val activeTimers = dao.getActiveTimers()
        assertEquals(1, activeTimers.size)
        assertEquals("APP_PASS", activeTimers.first().timerType)
        assertEquals("com.google.android.youtube", activeTimers.first().packageName)
        assertTrue(activeTimers.first().expiresAtUtc > nowUtc)
        assertFalse(activeTimers.first().packageName == "com.example.game")
    }
}

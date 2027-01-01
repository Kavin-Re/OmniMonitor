package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SaveGraceAndMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun rule(budgetMin: Int) = LockRuleEntity(
        ruleId = "games",
        name = "Games",
        isPoolRule = true,
        dailyBudgetMs = budgetMin * 60_000L,
        maxSessionMs = 0L,
        cooldownMinutes = 0,
        gapForgivenessMs = 90_000L,
        zoneId = "UTC",
        resetHour = 4,
        rolloverEnabled = false,
        enabled = true,
        strictMode = false,
        updatedAtUtc = 0L
    )

    @Test
    fun extraTime_renewsSaveGraceOnlyWhenIncreasedByAtLeast5Min() {
        val exhaustedAt60 = LockPoolUsageEntity(
            ruleId = "games",
            cycleKey = "2027-01-01",
            packageName = "*",
            userSerial = -1,
            usedMs = 62 * 60_000L,
            saveGraceUsed = true,
            lastUpdatedUtc = 0L,
            saveGraceBudgetMs = 60 * 60_000L
        )
        // +2m -> 62m total: no second grace.
        assertFalse(SaveGrace.isLeft(exhaustedAt60, 62 * 60_000L))
        // Lowering budget -> never creates grace.
        assertFalse(SaveGrace.isLeft(exhaustedAt60, 30 * 60_000L))
        // +15m -> 75m total: second grace IS available at 75m!
        assertTrue(SaveGrace.isLeft(exhaustedAt60, 75 * 60_000L))

        val tickAt75 = SessionEnforcementEngine.evaluateTick(
            SessionTickInput(
                rule = rule(75),
                poolUsage = exhaustedAt60.copy(usedMs = 75 * 60_000L),
                visiblePackages = setOf("com.game.test"),
                lockedMembers = setOf("com.game.test"),
                isInteractive = true,
                isKeyguardLocked = false,
                interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
                continuousSessionMs = 0L,
                gapSinceLastActiveMs = 0L,
                cooldownActive = false,
                deltaMs = 1_500L
            )
        )
        assertEquals(EnforcementAction.SAVE_GRACE_ACTIVE, tickAt75.action)
        assertFalse(
            LockStateEngine.isRuleLocked(
                RuleLockInput(
                    ruleId = "games",
                    members = setOf("com.game.test"),
                    usedMs = 75 * 60_000L,
                    effectiveBudgetMs = 75 * 60_000L,
                    saveGraceUsed = true,
                    hasActivePass = false,
                    studySprintActive = false,
                    cooldownActive = false,
                    scheduledLock = false,
                    saveGraceBudgetMs = 60 * 60_000L
                )
            )
        )
    }

    @Test
    fun migration2To3_populatesSaveGraceBudgetMsFromUsedMs() {
        val dbName = "migration_2_3_test.db"
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE `lock_pool_usage` (`ruleId` TEXT NOT NULL, `cycleKey` TEXT NOT NULL, " +
                                "`packageName` TEXT NOT NULL, `userSerial` INTEGER NOT NULL, `usedMs` INTEGER NOT NULL, " +
                                "`saveGraceUsed` INTEGER NOT NULL, `lastUpdatedUtc` INTEGER NOT NULL, " +
                                "PRIMARY KEY(`ruleId`, `cycleKey`, `packageName`, `userSerial`))"
                        )
                        db.execSQL(
                            "INSERT INTO `lock_pool_usage` VALUES ('games', '2027-01-01', '*', -1, 3720000, 1, 1000)"
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val rawDb = helper.writableDatabase
        AppDatabase.MIGRATION_2_3.migrate(rawDb)
        rawDb.query("SELECT saveGraceBudgetMs FROM lock_pool_usage WHERE ruleId = 'games'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(3_720_000L, c.getLong(0))
        }
        rawDb.close()
        context.deleteDatabase(dbName)
    }
}

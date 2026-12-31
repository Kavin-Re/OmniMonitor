package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GrantsLedgerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val game = "com.example.racer"
    private val secret = ByteArray(20) { (it + 1).toByte() }
    private val dao get() = AppDatabase.getInstance(context).lockDao()

    @Before
    fun setUp() {
        android.os.SystemClock.setCurrentTimeMillis(now)
        GameLockoutCoordinator.resetReconcilerForTest()
        GameLockoutCoordinator.drillModeEnabled = false
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
    }

    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun pool(): LockRuleEntity = runBlocking {
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context).copy(enabled = true, dailyBudgetMs = 45 * 60_000L)
        dao.upsertRule(rule)
        for (id in listOf("sleep", "study")) GameLockoutCoordinator.setScheduleEnabled(context, id, false)
        GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, game, true)
        rule
    }

    private fun allowance(rule: LockRuleEntity, at: Long = now) = runBlocking { GrantsLedger.allowance(context, rule, at) }

    private fun parentSends(type: ParentCommandType, minutes: Int, seq: Long): String = runBlocking {
        val token = ParentCommandEngine.signCommand(
            secret, type, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, minutes, seq, now
        ).toTokenString()
        GameLockoutCoordinator.applySignedParentCommand(context, token)
    }

    private fun pair() = ParentCommandEngine.setPairedSecretBase32(context, TotpEngine.encodeBase32(secret))

    @Test
    fun lockNow_beatsARunningPassAndHolidayGrace_andKeepsTheBudget() = runBlocking {
        val rule = pool()
        pair()
        parentSends(ParentCommandType.SET_HOLIDAY_GRACE, 30, 101)
        parentSends(ParentCommandType.GRANT_PASS, 60, 102)
        GameLockoutCoordinator.tickEnforcement(context)
        assertFalse(game in GameLockoutCoordinator.currentlyLockedPackages)

        assertEquals("Locked by Parent for 30m.", parentSends(ParentCommandType.LOCK_NOW, 30, 103))
        GameLockoutCoordinator.tickEnforcement(context)
        assertTrue(game in GameLockoutCoordinator.currentlyLockedPackages)
        assertTrue(dao.getActiveTimers().none { it.timerType == "PASS" })
        assertEquals(45 * 60_000L, dao.getRule(rule.ruleId)!!.dailyBudgetMs)

        val later = allowance(rule, now + 31 * 60_000L)
        assertFalse(later.lockNow)
        assertEquals(75 * 60_000L, later.effectiveBudgetMs)
    }

    @Test
    fun lockNowWithoutMinutes_endsAtTheDailyReset_andANewPassEndsIt() = runBlocking {
        val rule = pool()
        pair()
        parentSends(ParentCommandType.LOCK_NOW, 0, 101)
        val reset = LockPolicyEngine.nextResetUtcMs(now, rule.zoneId, rule.resetHour)
        assertEquals(reset, allowance(rule).lockNowUntilUtc)
        assertFalse(allowance(rule, reset + 1).lockNow)
        assertEquals("Granted +240m pass by Parent.", parentSends(ParentCommandType.GRANT_PASS, 600, 102))
        assertNull(allowance(rule).lockNowUntilUtc)
    }

    @Test
    fun earnedTime_lastsOneCycleOnly() = runBlocking {
        val rule = pool()
        GameLockoutCoordinator.grantEarnedTimeMinutes(context, 15)
        GameLockoutCoordinator.grantEarnedTimeMinutes(context, 15)
        assertEquals(75 * 60_000L, allowance(rule).effectiveBudgetMs)
        assertEquals(45 * 60_000L, allowance(rule, now + day).effectiveBudgetMs)
    }

    @Test
    fun borrowing_worksOncePerCycle_andIsRepaidTheNextDay() = runBlocking {
        val rule = pool()
        assertTrue(GrantsLedger.borrowFromTomorrow(context, rule, 15, now))
        assertFalse(GrantsLedger.borrowFromTomorrow(context, rule, 15, now))
        assertEquals(60 * 60_000L, allowance(rule).effectiveBudgetMs)
        assertEquals(30 * 60_000L, allowance(rule, now + day).effectiveBudgetMs)
        assertEquals(45 * 60_000L, allowance(rule, now + 2 * day).effectiveBudgetMs)
    }

    @Test
    fun oldHolidayGrace_isMovedInWithAnEndDate() = runBlocking {
        val rule = pool()
        val prefs = context.getSharedPreferences("omnimonitor_parent_child", Context.MODE_PRIVATE)
        prefs.edit().putInt("holiday_grace_min", 30).commit()
        assertEquals(30, allowance(rule).holidayGraceMinutes)
        assertFalse(prefs.contains("holiday_grace_min"))
        assertEquals(30, allowance(rule, now + 13 * day).holidayGraceMinutes)
        assertEquals(0, allowance(rule, now + 15 * day).holidayGraceMinutes)
    }

    @Test
    fun nextReset_isTheEndOfTheCurrentCycle_beforeAndAfterTheResetHour() {
        for (offset in 0L until 24L) {
            val at = now + offset * 3_600_000L
            val reset = LockPolicyEngine.nextResetUtcMs(at, "Europe/Berlin", 4)
            val key = LockPolicyEngine.computeCycleKey(at, "Europe/Berlin", 4)
            assertEquals(key, LockPolicyEngine.computeCycleKey(reset - 1, "Europe/Berlin", 4))
            assertTrue(key != LockPolicyEngine.computeCycleKey(reset, "Europe/Berlin", 4))
        }
    }

    @Test
    fun databaseFromVersion1_opensWithItsRulesKept() = runBlocking {
        val file = context.getDatabasePath(AppDatabase.DB_NAME).apply { parentFile!!.mkdirs() }
        val schema = JSONObject(File("schemas/com.omnimonitor.app.core.database.AppDatabase/1.json").readText())
            .getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                fun run(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", table))
                run(entity.getString("createSql"))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) run(indices.getJSONObject(j).getString("createSql"))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL(
                "INSERT INTO lock_rules (ruleId,name,isPoolRule,dailyBudgetMs,maxSessionMs,cooldownMinutes,gapForgivenessMs," +
                    "zoneId,resetHour,rolloverEnabled,enabled,strictMode,updatedAtUtc) " +
                    "VALUES ('kept','Kept',1,1200000,0,0,0,'UTC',4,0,1,0,1)"
            )
            db.version = 1
        }
        // Room checks every table against the current entities here and throws on a mismatch.
        assertEquals(1_200_000L, dao.getRule("kept")!!.dailyBudgetMs)
        assertTrue(AppDatabase.getInstance(context).grantDao().getLive("kept", now).isEmpty())
    }
}

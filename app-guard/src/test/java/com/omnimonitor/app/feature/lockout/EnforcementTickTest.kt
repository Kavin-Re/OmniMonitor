package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Runs the real tick against the real database, with no app in the foreground. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EnforcementTickTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val game = "com.example.racer"
    private val now = 1_800_000_000_000L
    private val commands = mutableListOf<String>()
    private lateinit var dao: LockDao

    @Before
    fun setUp() = runBlocking {
        android.os.SystemClock.setCurrentTimeMillis(now)
        GameLockoutCoordinator.resetReconcilerForTest()
        GameLockoutCoordinator.drillModeEnabled = false
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { commands += it; 0 to "" }
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = game
                applicationInfo = ApplicationInfo().apply { packageName = game; uid = 10_123 }
            }
        )
        dao = AppDatabase.getInstance(context).lockDao()
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 60_000L))
        GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, game, true)
        for (id in listOf("sleep", "study")) GameLockoutCoordinator.setScheduleEnabled(context, id, false)
        dao.upsertSuspension(LockSuspensionEntity(game, 0, rule.ruleId, 1L, false, null, "SUSPENDED"))
        commands.clear()
    }

    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun useUpBudget() = runBlocking {
        val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)!!
        dao.upsertPoolUsage(
            LockPoolUsageEntity(
                ruleId = rule.ruleId,
                cycleKey = LockPolicyEngine.computeCycleKey(now, rule.zoneId, rule.resetHour),
                packageName = LockPolicyEngine.UNION_PACKAGE, userSerial = -1,
                usedMs = 10 * 60 * 60_000L, saveGraceUsed = true, lastUpdatedUtc = now
            )
        )
    }

    @Test
    fun newCycle_unsuspendsTheGameWithoutOpeningIt() = runBlocking {
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(1, commands.count { it.contains("unsuspend --user 0 $game") })
        assertTrue(dao.getActiveSuspensions().isEmpty())
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(1, commands.count { it.contains("unsuspend") })
    }

    @Test
    fun budgetUsedUp_onTheLauncher_keepsTheGameLockedAndSuspended() = runBlocking {
        useUpBudget()
        GameLockoutCoordinator.tickEnforcement(context)
        assertTrue(game in GameLockoutCoordinator.currentlyLockedPackages)
        assertEquals(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID, GameLockoutCoordinator.lockedRuleByPackage[game])
        assertEquals(listOf(game), dao.getActiveSuspensions().map { it.packageName })
        assertTrue(commands.none { it.contains("unsuspend") })
    }

    @Test
    fun releaseWithoutPrivileges_keepsTheRow_andTheNextTickFinishesIt() = runBlocking {
        PrivilegedShellExecutor.testExecutor = null
        GameLockoutCoordinator.releaseAllLocks(context)
        assertEquals(1, dao.getActiveSuspensions().size)
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { commands += it; 0 to "" }
        GameLockoutCoordinator.tickEnforcement(context)
        assertTrue(dao.getActiveSuspensions().isEmpty())
    }

    @Test
    fun ruleTurnedOff_releasesTheGame() = runBlocking {
        useUpBudget()
        dao.getEnabledRules().forEach { dao.upsertRule(it.copy(enabled = false)) }
        GameLockoutCoordinator.tickEnforcement(context)
        assertTrue(dao.getActiveSuspensions().isEmpty())
    }
}

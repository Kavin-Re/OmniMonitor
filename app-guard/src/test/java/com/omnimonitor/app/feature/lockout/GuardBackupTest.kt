package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.resilience.DatabaseBackup
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GuardBackupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pass = "correct horse".toCharArray()
    private val db get() = AppDatabase.getInstance(context)
    private val poolId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID

    @Before
    fun setUp() = runBlocking {
        GameLockoutCoordinator.resetReconcilerForTest()
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        setBudget(45)
    }

    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
        AppDatabase.replaceWhileClosed { }
    }

    private suspend fun setBudget(minutes: Int) =
        db.lockDao().upsertRule(db.lockDao().getRule(poolId)!!.copy(dailyBudgetMs = minutes * 60_000L))

    private suspend fun budget() = db.lockDao().getRule(poolId)!!.dailyBudgetMs / 60_000L

    private fun export() = ByteArrayOutputStream().also { GuardBackup.of(context).export(it, pass) }.toByteArray()

    @Test
    fun changesStillInTheWriteAheadLog_areInTheBackup_andComeBack() = runBlocking {
        assertTrue("the row must still be in the log", File(context.getDatabasePath(AppDatabase.DB_NAME).path + "-wal").length() > 0)
        val backup = export()
        setBudget(10)
        GuardBackup.restore(context, backup.inputStream(), pass)
        // The next caller gets a working database, and the tick can use it.
        assertEquals(45, budget())
        GameLockoutCoordinator.tickEnforcement(context)
        assertFalse(context.getDatabasePath(AppDatabase.DB_NAME + ".restore").exists())
    }

    @Test
    fun theAndroid10Copy_alsoContainsTheLog() {
        val target = File(context.cacheDir, "copy.db")
        SQLiteDatabase.openDatabase(context.getDatabasePath(AppDatabase.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            val copy = DatabaseBackup::class.java.declaredMethods.first { m -> m.name.startsWith("copyWhileLocked") }
            copy.isAccessible = true
            copy.invoke(GuardBackup.of(context), it, target)
        }
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
            copy.rawQuery("SELECT dailyBudgetMs FROM lock_rules WHERE ruleId = ?", arrayOf(poolId)).use {
                assertTrue(it.moveToFirst())
                assertEquals(45 * 60_000L, it.getLong(0))
            }
        }
    }

    @Test
    fun badBackups_areRefused_andTheCurrentDataStays() = runBlocking {
        val good = export()
        val damaged = good.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val foreign = File(context.cacheDir, "other.db").also { file ->
            SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("CREATE TABLE notes (a TEXT)"); it.version = 1 }
        }.readBytes()
        val cases = mapOf(
            "damaged" to damaged,
            "cut short" to good.copyOf(good.size / 2),
            "another app" to EncryptedBackupEngine.encryptBytes(foreign, pass),
            "not a database" to EncryptedBackupEngine.encryptBytes(ByteArray(200_000) { 7 }, pass)
        )
        setBudget(10)
        for ((name, bytes) in cases) {
            assertThrows(name, DatabaseBackup.RejectedException::class.java) {
                runBlocking { GuardBackup.restore(context, bytes.inputStream(), pass) }
            }
            assertEquals(name, 10, budget())
        }
        assertThrows(DatabaseBackup.RejectedException::class.java) {
            runBlocking { GuardBackup.restore(context, good.inputStream(), "wrong horse".toCharArray()) }
        }
        assertEquals(10, budget())
    }

    @Test
    fun aSecretFromAnotherPhone_isTurnedOffSoThePinStillWorks() = runBlocking {
        db.lockDao().upsertTotpConfig(TotpConfigEntity(1, true, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L))
        val backup = export()
        assertTrue(GuardBackup.restore(context, backup.inputStream(), pass) { false }.authenticatorMustBeSetUpAgain)
        assertFalse(db.lockDao().getTotpConfig()!!.enabled)
        assertFalse(GuardBackup.restore(context, backup.inputStream(), pass) { true }.authenticatorMustBeSetUpAgain)
        assertTrue(db.lockDao().getTotpConfig()!!.enabled)
    }
}

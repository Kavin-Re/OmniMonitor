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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GuardBackupTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pass = "correct horse".toCharArray()
    private val db get() = AppDatabase.getInstance(context)
    private val poolId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID

    @Before
    fun setUp() = runBlocking {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        setBudget(45)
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

    private fun fullExport() = ByteArrayOutputStream().also { GuardBackup.export(context, it, pass) }.toByteArray()

    private fun choose(on: Boolean) = with(GameLockoutCoordinator) {
        setSleepWindow(context, if (on) 21 * 60 else 60, if (on) 6 * 60 else 120)
        setScheduleEnabled(context, "sleep", on)
        setScheduleEnabled(context, "study", on)
        setMindfulPauseEnabled(context, on)
        setCountOnlyYoutubeEnabled(context, on)
        UrlBarGamingWatcher.setShortsBlockingEnabled(context, on)
        DailyWrapUpNotifier.setEnabled(context, !on)
        GameLaunchPromptManager.setEnabled(context, !on)
        SharedAppSessionManager.setSharedModeEnabled(context, on)
    }

    private fun webBlocking() = context.getSharedPreferences("omni_firewall_config", Context.MODE_PRIVATE).getBoolean("gaming_pack", false)

    private fun assertChosen(on: Boolean) {
        val label = "choices of the ${if (on) "first" else "second"} kind"
        assertEquals(label, if (on) 21 * 60 else 60, GameLockoutCoordinator.sleepSchedule.startMinuteOfDay)
        assertEquals(label, on, GameLockoutCoordinator.sleepSchedule.enabled)
        assertEquals(label, on, GameLockoutCoordinator.studySchedule.enabled)
        assertEquals(label, on, GameLockoutCoordinator.mindfulPauseEnabled)
        assertEquals(label, on, GameLockoutCoordinator.isCountOnlyYoutubeEnabled(context))
        assertEquals(label, on, UrlBarGamingWatcher.loadShortsBlockingPref(context))
        assertEquals(label, !on, DailyWrapUpNotifier.isEnabled(context))
        assertEquals(label, !on, GameLaunchPromptManager.isEnabled(context))
        assertEquals(label, on, SharedAppSessionManager.isSharedModeActive(context))
    }

    @Test
    fun theSwitches_comeBackToo_onANewInstallation() = runBlocking {
        choose(true)
        WebGameBlocking.setEnabled(context, true)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        SelfProtection.setEnabled(context, true)
        val backup = fullExport()

        // A new installation: other choices, no PIN, no protection.
        choose(false)
        WebGameBlocking.setEnabled(context, false)
        ParentCommandEngine.clearLocalParentPin(context)
        SelfProtection.setEnabled(context, false)
        setBudget(10)
        val notice = GuardBackup.restore(context, backup.inputStream(), pass).notice
        assertEquals(45, budget())
        assertChosen(true)
        assertTrue(webBlocking())
        assertTrue(notice.restored.any { "Night Quiet (21:00–06:00): on" in it })

        // The PIN is not in the file, and without one protection would lock everybody out.
        assertTrue(GuardBackup.isWaitingForPin(context))
        assertFalse(SelfProtection.isEnabled(context))
        assertFalse(GuardBackup.finishWithNewPin(context, db.lockDao(), "12"))
        assertTrue(GuardBackup.finishWithNewPin(context, db.lockDao(), "7315"))
        assertFalse(GuardBackup.isWaitingForPin(context))
        assertTrue(ParentCommandEngine.verifyLocalParentPin(context, "7315"))
        assertTrue(SelfProtection.isEnabled(context))
        assertTrue(GuardBackup.notice(context)!!.steps.isNotEmpty())
        GuardBackup.dismissNotice(context)
        assertEquals(null, GuardBackup.notice(context))
        WebGameBlocking.setEnabled(context, false)
    }

    @Test
    fun secretsAndIdentity_areNotInTheFile() {
        ParentCommandEngine.setLocalParentPin(context, "4829")
        ParentCommandEngine.setPairedSecretBase32(context, "JBSWY3DPEHPK3PXP")
        ParentCommandEngine.getDeviceTag(context)
        ParentCommandEngine.nextParentSequence(context)
        val settings = GuardSettings.toJson(context)
        assertFalse("omnimonitor_parent_child" in settings.toString())
        assertFalse("JBSWY3DPEHPK3PXP" in settings.toString())
    }

    @Test
    fun aRefusedFile_changesNoSwitch() = runBlocking {
        choose(true)
        val good = fullExport()
        val broken = ByteArrayOutputStream().also { GuardBackup.of(context).export(it, pass, "{not json".toByteArray()) }.toByteArray()
        choose(false)
        for ((bytes, secret) in listOf(good to "wrong horse", good.copyOf(good.size / 2) to "correct horse", broken to "correct horse")) {
            assertThrows(DatabaseBackup.RejectedException::class.java) {
                runBlocking { GuardBackup.restore(context, bytes.inputStream(), secret.toCharArray()) }
            }
            assertChosen(false)
            assertEquals(null, GuardBackup.notice(context))
        }
    }

    @Test
    fun anOlderFile_isReadable_andSaysThatTheSwitchesAreMissing() = runBlocking {
        val old = export()
        choose(true)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        val notice = GuardBackup.restore(context, old.inputStream(), pass).notice
        assertChosen(true)
        assertTrue(notice.steps.any { "older version" in it })
        assertFalse("this phone still has its PIN", notice.needsPin)
        assertTrue(ParentCommandEngine.verifyLocalParentPin(context, "4829"))
    }

    @Test
    fun wrongKindsOfValues_fallBackToTheDefault() {
        choose(true)
        GuardSettings.apply(context, org.json.JSONObject(
            """{"prefs":{"omnimonitor_lock_state":{"sleep_start_min":99999,"sleep_enabled":"yes"},"omnimonitor_parent_child":{"role":"CHILD_MANAGED"}}}"""
        ))
        assertEquals(24 * 60 - 1, GameLockoutCoordinator.sleepSchedule.startMinuteOfDay)
        assertFalse(GameLockoutCoordinator.sleepSchedule.enabled)
        assertEquals(DeviceRole.STANDALONE, ParentCommandEngine.getRole(context))
    }
}

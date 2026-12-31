package com.omnimonitor.app.feature.lockout

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GuardPolicyFixesTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = AppDatabase.getInstance(context).lockDao()

    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
        AppDatabase.getInstance(context).close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    private fun makeDeviceOwner() {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        shadowOf(dpm).setDeviceOwner(ComponentName(context, OmniDeviceAdminReceiver::class.java))
    }

    @Test
    fun childRestriction_byFlavorRoleAndDeviceOwner() {
        for (shared in listOf(true, false)) for (role in DeviceRole.entries) for (owner in listOf(true, false)) {
            val expected = role == DeviceRole.CHILD_MANAGED || (owner && !shared)
            assertEquals("shared=$shared role=$role owner=$owner", expected, ChildModePolicy.isChildRestricted(role, owner, shared))
        }
        // The build decides when nothing is passed.
        assertEquals(!com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY, ChildModePolicy.isChildRestricted(DeviceRole.STANDALONE, isDeviceOwner = true))
    }

    @Test
    fun shellCommands_useTheUserIdNotTheSerial() = runBlocking {
        ShadowProcess.setUid(1_010_123)
        val users = context.getSystemService(UserManager::class.java)
        shadowOf(users).setSerialNumberForUser(Process.myUserHandle(), 11)
        assertEquals(10, ReinstallGuard.currentUserId())
        val commands = mutableListOf<String>()
        val shell = ShellCommandExecutor { commands += it; 0 to "" }
        LockoutEnforcer.suspendPackageWithJournal(context, dao, "r", "com.game.a", 11, "t", shell)
        LockoutEnforcer.unsuspendPackageWithJournal(dao, "com.game.a", 11, "t", shell)
        LockoutEnforcer.forceStopAfterGrace(dao, "r", "com.game.a", 11, "t", shell)
        assertEquals(3, commands.size)
        assertTrue(commands.toString(), commands.all { "--user 10 " in it })
    }

    @Test
    fun suspendingAProtectedPackage_reportsItAsFailed() {
        makeDeviceOwner()
        assertEquals(
            listOf(context.packageName),
            DeviceOwnerEnforcer.suspendPackagesNative(context, listOf(context.packageName), true)
        )
    }

    @Test
    fun grayscale_goesThroughTheShellAndReportsFailure() {
        val commands = mutableListOf<String>()
        assertTrue(DeviceOwnerEnforcer.setGrayscaleWindDown(true) { commands += it; 0 to "" })
        assertEquals("settings put secure accessibility_display_daltonizer_enabled 1", commands.first())
        assertFalse(DeviceOwnerEnforcer.setGrayscaleWindDown(true) { 1 to "denied" })
    }

    @Test
    fun oldCrash_doesNotDegradeProtection() {
        val am = shadowOf(context.getSystemService(ActivityManager::class.java))
        fun reasons() = ProtectionHealthMonitor.evaluate(context, true, true, true, 0L).degradedReasons
        fun crash(hoursAgo: Long) = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(context.packageName)
            .setReason(ApplicationExitInfo.REASON_CRASH)
            .setTimestamp(System.currentTimeMillis() - hoursAgo * 3_600_000L)
            .build()
        am.addApplicationExitInfo(crash(72))
        assertFalse("RECENT_CRASH_OR_ANR" in reasons())
        am.addApplicationExitInfo(crash(1))
        assertTrue("RECENT_CRASH_OR_ANR" in reasons())
    }

    @Test
    fun bleReply_canBeReadInPartsOnASmallMtu() {
        val message = ByteArray(500) { it.toByte() }
        val reader = BleReplyReader(BleChunkCodec.encodeChunks(message, 180))
        val assembler = BleChunkAssembler()
        var merged: ByteArray? = null
        while (merged == null) {
            var chunk = ByteArray(0)
            do {
                // The Bluetooth stack cuts each answer to MTU - 1 bytes and asks again from there.
                val part = reader.read(chunk.size)!!.take(22).toByteArray()
                chunk += part
            } while (part.size == 22)
            assertTrue("The reply ended early", chunk.isNotEmpty())
            merged = assembler.offer(chunk)
        }
        assertArrayEquals(message, merged)
        assertEquals(0, reader.read(0)!!.size)
        assertNull(reader.read(5))
    }

    private suspend fun use(ruleId: String, day: String, minutes: Long) = dao.upsertPoolUsage(
        LockPoolUsageEntity(
            ruleId = ruleId, cycleKey = day, packageName = LockPolicyEngine.UNION_PACKAGE, userSerial = LockPolicyEngine.UNION_USER_SERIAL,
            usedMs = minutes * 60_000L, saveGraceUsed = false, lastUpdatedUtc = 0L
        )
    )

    @Test
    fun usageSummary_hasTheStreakAndTheCustomRulesOwnMinutes() = runBlocking {
        val base = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            .copy(dailyBudgetMs = 60 * 60_000L, zoneId = "UTC", resetHour = 4)
        val custom = base.copy(ruleId = "custom_1", name = "Social")
        dao.upsertRule(base)
        dao.upsertRule(custom)
        val today = LocalDate.of(2026, 5, 10)
        fun key(back: Long) = LockPolicyEngine.computeCycleKey(
            today.minusDays(back).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), base.zoneId, base.resetHour
        )
        // Nothing was used two days ago, so that day has no row. It still counts.
        use(base.ruleId, key(1), 20)
        use(base.ruleId, key(3), 20)
        use(base.ruleId, key(0), 5)
        use(custom.ruleId, key(0), 42)
        val noon = today.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

        val games = FocusStreakTracker.load(dao, base, noon)
        assertEquals(3, games.streak.streakDays)
        assertEquals(5 * 60_000L, games.today?.usedMs)
        assertEquals(42 * 60_000L, FocusStreakTracker.load(dao, custom, noon).today?.usedMs)
    }

    @Test
    fun windDownReminder_startsTheChosenMinutesBeforeNightQuiet() {
        val night = LockScheduleWindow("sleep", "Night", 23 * 60, 7 * 60, zoneId = "UTC", enabled = true)
        fun at(hour: Int, minute: Int) = LocalDateTime.of(2026, 5, 10, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertFalse(WindDownReminder.isDue(night, 10, at(22, 49)))
        assertTrue(WindDownReminder.isDue(night, 10, at(22, 50)))
        assertFalse(WindDownReminder.isDue(night, 5, at(22, 50)))
        assertFalse(WindDownReminder.isDue(night, 10, at(23, 0)))
        assertFalse(WindDownReminder.isDue(night.copy(enabled = false), 10, at(22, 50)))
        assertTrue(WindDownReminder.isDue(night.copy(startMinuteOfDay = 5), 10, at(23, 56)))
    }

    @Test
    fun windDownReminder_isPostedOnAChildPhone() {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val before = GameLockoutCoordinator.sleepSchedule
        try {
            GameLockoutCoordinator.sleepSchedule = LockScheduleWindow("sleep", "Night", 23 * 60, 7 * 60, zoneId = "UTC", enabled = true)
            WindDownReminder.setMinutesBefore(context, 10)
            val due = LocalDateTime.of(2026, 5, 10, 22, 52).toInstant(ZoneOffset.UTC).toEpochMilli()
            val shown = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
            WindDownReminder.check(context, due)
            assertEquals(0, shown.size())
            ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
            WindDownReminder.check(context, due)
            assertEquals(1, shown.size())
        } finally {
            GameLockoutCoordinator.sleepSchedule = before
        }
    }

    private fun sharedIntent(): Intent {
        val chooser = shadowOf(context as android.app.Application).nextStartedActivity
        @Suppress("DEPRECATION")
        return chooser.getParcelableExtra(Intent.EXTRA_INTENT)!!
    }

    @Test
    fun sharedToken_usesOnlyTheAppsOwnLink() {
        ShareLinkUtils.shareTokenLink(context, "Family Pass", "OMNI1|PASS|games|15")
        val text = sharedIntent().getStringExtra(Intent.EXTRA_TEXT)!!
        assertFalse(text.contains("http"))
        val link = text.lines().single { it.startsWith("omnimonitor://") }
        assertEquals("OMNI1|PASS|games|15", ShareLinkUtils.extractTokenFromUri(Uri.parse(link)))
    }

    @Test
    fun digest_isSharedAsAWholeFile() {
        val csv = "a,b\n".repeat(2_000)
        val file = ShareLinkUtils.shareCsv(context, "Digest", "digest.csv", csv)
        assertEquals("exports", file.parentFile?.name)
        assertEquals(csv, file.readText())
        val intent = sharedIntent()
        assertEquals("text/csv", intent.type)
        assertNull(intent.getStringExtra(Intent.EXTRA_TEXT))
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        assertEquals("digest.csv", uri.lastPathSegment)
    }
}

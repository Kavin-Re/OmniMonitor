package com.omnimonitor.app.feature.lockout

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class ParentAuditTrackerTest {
    @get:Rule(order = 0) val state = GuardStateRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pool = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
    private val dao get() = AppDatabase.getInstance(context).lockDao()

    @Before
    fun setUp() = runBlocking {
        SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        ParentCommandEngine.setLocalParentPin(context, "4829")
        GameLockoutCoordinator.ensureDefaultGamesPool(context)
        Unit
    }

    private fun later(minutes: Long) = ShadowSystemClock.advanceBy(Duration.ofMinutes(minutes))
    private fun now() = TrustedTimeClock.now(context = context).trustedUtcMs
    private suspend fun rows(type: String): List<LockEventEntity> =
        dao.getLockEventsBetween(0L, Long.MAX_VALUE).filter { it.eventType == type }.sortedBy { it.timestampUtc }
    private suspend fun alerts() = rows(ParentAuditTracker.SUSPICIOUS).map { it.detail }
    private suspend fun door(code: String) =
        TotpVerificationService.verifyWithPinOrTotp(context, dao, code, now(), SystemClock.elapsedRealtime())

    @Test
    fun oneVisit_isNeverSuspicious_howeverMuchIsGiven() = runBlocking {
        assertTrue(OwnerAuth.unlock(context, dao, "4829").authorized)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        ExtraTime.add(context, pool, 15, "console", OwnerSession.unlock)
        startQuickPass(context, pool, 15, "console", OwnerSession.unlock)
        ParentModeManager.startForOwner(context, OwnerSession.unlock)
        assertEquals(emptyList<String>(), alerts())
        assertEquals("15m · PIN", rows(ParentAuditTracker.QUICK_PASS).single().detail)
        assertEquals("PIN", rows(ParentAuditTracker.MODE_STARTED).single().detail)
    }

    @Test
    fun aQuickPassAfterWrongPins_isOneAlert_thatNamesIt() = runBlocking {
        repeat(2) { door("111$it") }
        val unlock = door("4829").unlock
        applyGrant(context, pool, "game", ParentGrant.PASS_15, "lock_screen", unlock = unlock)
        applyGrant(context, pool, "com.google.android.youtube", ParentGrant.THIS_APP, "lock_screen", unlock = unlock)
        assertEquals(listOf("Parent page opened, Quick Pass given, This App Only given · 2 wrong PIN tries beforehand"), alerts())
        assertEquals(1, rows(ParentAuditTracker.APP_ONLY_STARTED).size)
    }

    @Test
    fun oneWrongPin_orTwoLongAgo_areNothing() = runBlocking {
        door("1111")
        assertTrue(door("4829").authorized)
        later(61)
        repeat(2) { door("111$it") }
        later(16)
        assertTrue(door("4829").authorized)
        assertEquals(emptyList<String>(), alerts())
    }

    @Test
    fun twoPinUnlocksWithinAnHour_areFlagged_laterOnesAreNot() = runBlocking {
        door("4829")
        later(61)
        door("4829")
        assertEquals(emptyList<String>(), alerts())
        later(30)
        door("4829")
        assertEquals(listOf("Parent page opened · 2 PIN unlocks within an hour"), alerts())
    }

    @Test
    fun nightQuietIsAReason_studyHoursAreNot() = runBlocking {
        val sleep = GameLockoutCoordinator.sleepSchedule
        val study = GameLockoutCoordinator.studySchedule
        try {
            val always = { s: LockScheduleWindow -> s.copy(enabled = true, startMinuteOfDay = 0, endMinuteOfDay = 24 * 60 - 1) }
            GameLockoutCoordinator.studySchedule = always(study)
            door("4829")
            assertEquals(emptyList<String>(), alerts())
            later(61)
            GameLockoutCoordinator.studySchedule = study
            GameLockoutCoordinator.sleepSchedule = always(sleep)
            door("4829")
            assertEquals(listOf("Parent page opened · during Night Quiet"), alerts())
        } finally {
            GameLockoutCoordinator.sleepSchedule = sleep
            GameLockoutCoordinator.studySchedule = study
        }
    }

    @Test
    fun otherWaysIn_areNeverThePin() = runBlocking {
        val (plain, codes) = TotpEngine.generateRecoveryCodes(3)
        dao.insertRecoveryCodes(codes)
        repeat(2) { door("111$it") }
        repeat(3) { i ->
            val opened = OwnerAuth.unlock(context, dao, plain[i])
            assertEquals(UnlockMethod.RECOVERY, opened.method)
            ExtraTime.add(context, pool, 15, "console", OwnerSession.unlock)
        }
        assertTrue(rows(ParentAuditTracker.EXTRA_TIME).all { it.detail.endsWith(" · Recovery") })

        val secret = ByteArray(20) { it.toByte() }
        dao.upsertTotpConfig(TotpConfigEntity(1, true, false, "SHA1", 6, 30, "a", "x", "y", -1L, 0, 0L, 0L))
        repeat(2) {
            later(1)
            val code = TotpEngine.generateCodeAtTime(secret, now() / 1000L)
            val opened = TotpVerificationService.verifyWithPinOrTotp(context, dao, code, now(), SystemClock.elapsedRealtime()) { secret }
            assertEquals(UnlockMethod.TOTP, opened.unlock?.method)
            applyGrant(context, pool, "game", ParentGrant.PASS_15, "lock_screen", unlock = opened.unlock)
        }
        // A finger is no code: its row names no method.
        repeat(2) { applyGrant(context, pool, "game", ParentGrant.PASS_15, "owner_biometric") }
        assertEquals(listOf("15m · TOTP", "15m · TOTP", "15m", "15m"), rows(ParentAuditTracker.QUICK_PASS).sortedBy { it.id }.map { it.detail })
        assertEquals(emptyList<String>(), alerts())
    }

    @Test
    fun wrongCodes_areWrittenDown_withoutAPinToo_butNotWhileEntryIsPaused() = runBlocking {
        repeat(8) { door("111$it") }
        assertEquals(5, rows(ParentAuditTracker.PIN_FAILED).size)
    }

    @Test
    fun parentMode_endsWhenItReallyEnded() = runBlocking {
        val start = now()
        ParentModeManager.startForOwner(context, ParentUnlock(UnlockMethod.PIN, start))
        ParentAuditTracker.recordParentModeForegroundApp(context, "com.some.app")
        later(5)
        ParentModeManager.onScreenOff(context, isKeyguardLocked = true)
        later(9 * 60)
        GameLockoutCoordinator.tickEnforcement(context)
        val end = rows(ParentAuditTracker.MODE_ENDED).single()
        assertEquals("Lasted 5m · PIN · Apps: com.some.app", end.detail)
        assertEquals(start + 5 * 60_000L, end.timestampUtc)
    }

    @Test
    fun parentMode_isOverTwentySecondsAfterTheScreenWentOff_howeverLateSomebodyLooks() = runBlocking {
        val start = now()
        ParentModeManager.startForOwner(context, null)
        later(10)
        ParentModeManager.onScreenOff(context)
        later(300)
        ParentModeManager.onScreenBack(context, wasUnlocked = true)
        ParentAuditTracker.flush(context)
        assertEquals(start + 10 * 60_000L + ParentModeManager.SCREEN_OFF_GRACE_MS, rows(ParentAuditTracker.MODE_ENDED).single().timestampUtc)
    }

    @Test
    fun parentMode_isRecorded_afterAnHour_afterARestart_andWithAllLimitsOff() = runBlocking {
        val start = now()
        dao.upsertRule(dao.getRule(pool)!!.copy(enabled = false))
        ParentModeManager.startForOwner(context, null)
        later(30 * 60)
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(start + ParentModeManager.MAX_DURATION_MS, rows(ParentAuditTracker.MODE_ENDED).single().timestampUtc)

        // The phone was restarted in the middle, and nobody can tell what happened after the last look.
        val second = now()
        ParentModeManager.startForOwner(context, null)
        later(7)
        ParentModeManager.evaluateAndTick(context, SystemClock.elapsedRealtime(), true, false, setOf("some.app"))
        ParentModeManager.forgetInMemoryForTest()
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 9)
        later(20)
        GameLockoutCoordinator.tickEnforcement(context)
        assertEquals(second + 7 * 60_000L, rows(ParentAuditTracker.MODE_ENDED).last().timestampUtc)
    }

    @Test
    fun startingAgain_keepsTheFirstStart() = runBlocking {
        ParentModeManager.startForOwner(context, null)
        later(20)
        ParentModeManager.startForOwner(context, null)
        later(3)
        ParentModeManager.endNow(context)
        assertEquals(listOf("Lasted 23m"), rows(ParentAuditTracker.MODE_ENDED).map { it.detail })
    }

    @Test
    fun thisAppOnly_isRecordedAtBothEnds() = runBlocking {
        val start = now()
        applyGrant(context, pool, "com.google.android.youtube", ParentGrant.THIS_APP, "lock_screen", AdultSessionDuration.MIN_60)
        later(200)
        SharedAppSessionManager.getActiveAdultSession(context)
        ParentAuditTracker.flush(context)
        val end = rows(ParentAuditTracker.APP_ONLY_ENDED).single()
        assertEquals(start + 60 * 60_000L, end.timestampUtc)
        assertTrue(end.detail, end.detail.endsWith("60m"))
    }

    private suspend fun latest() = ParentAuditTracker.visibleAlert(
        context, dao.observeLockEventsOfTypes(listOf(ParentAuditTracker.SUSPICIOUS), 1).first().firstOrNull()
    )

    @Test
    fun theAlertStays_untilDismissed_andDismissingMakesNoNewOne() = runBlocking {
        repeat(2) { door("111$it") }
        door("4829")
        repeat(40) {
            later(1)
            OwnerAuth.recordEvent(dao, "OWNER_CHANGE", "$it", now())
        }
        val alert = latest()
        assertNotNull(alert)
        OwnerAuth.unlock(context, dao, "4829", now(), isReview = true)
        ParentAuditTracker.dismissSuspiciousAlert(context, alert!!.timestampUtc)
        ExtraTime.add(context, pool, 15, "console", OwnerSession.unlock)
        assertNull(latest())
        // Wrong tries after the alert still count, also when the PIN was typed to dismiss it.
        repeat(2) { door("111$it") }
        OwnerAuth.unlock(context, dao, "4829", now(), isReview = true)
        ExtraTime.add(context, pool, 15, "console", OwnerSession.unlock)
        assertNotNull(latest())
    }

    private fun openOverview() {
        runBlocking {
            repeat(2) { door("111$it") }
            ExtraTime.add(context, pool, 15, "lock_screen", door("4829").unlock)
        }
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 0) }
        compose.waitOnMain(30_000) { compose.onAllNodesWithText("Suspicious PIN activity", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theOverviewWithAnAlert_scrolls_andTellsAChildNothing() {
        openOverview()
        for (i in listOf(0, 1, 2, 1, 0)) {
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(i)
            compose.waitForIdle()
            compose.onAllNodesWithText("Needs Attention", substring = true).fetchSemanticsNodes().let { assertTrue(it.size <= 1) }
        }
        compose.onAllNodes(hasText("wrong PIN tries", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasText("Recent Parent", substring = true)).assertCountEquals(0)
    }

    @Test
    fun theUnlockedOverview_saysWhatHappened() {
        OwnerSession.open()
        openOverview()
        compose.onAllNodes(hasText("2 wrong PIN tries beforehand", substring = true)).assertCountEquals(2) // The card and the list.
        compose.onNode(hasText("Recent Parent", substring = true)).assertExists()
    }
}

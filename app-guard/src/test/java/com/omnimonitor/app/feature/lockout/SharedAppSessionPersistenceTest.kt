package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SharedAppSessionPersistenceTest {
    @get:Rule
    val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val youtube = "com.google.android.youtube"

    private fun setBootCount(count: Int) =
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, count)

    /** Forgets what is only in memory, as a killed process does. */
    private fun processDies() {
        SharedAppSessionManager::class.java.getDeclaredField("activeAdultSession").apply { isAccessible = true }.set(null, null)
    }

    private fun decision(target: String = youtube) = SharedAppSessionManager.evaluateSharedTarget(
        sharedModeActive = true, targetKey = target, remainingBudgetMs = 60_000L, isScheduledLock = false, context = context
    )

    @Test
    fun aTimedSession_survivesAKilledProcess_andStillEndsOnTime() {
        setBootCount(3)
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.MIN_15)
        processDies()
        assertEquals(SharedGateDecision.ALLOW_ADULT_UNCOUNTED, decision())
        processDies()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(15))
        assertEquals(SharedGateDecision.SHOW_CHOOSER, decision())
    }

    @Test
    fun aRestart_endsTheSession() {
        setBootCount(3)
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.UNTIL_LOCK)
        processDies()
        setBootCount(4)
        assertNull(SharedAppSessionManager.getActiveAdultSession(context))
        // Going back to the old number must not bring it back.
        setBootCount(3)
        assertNull(SharedAppSessionManager.getActiveAdultSession(context))
    }

    @Test
    fun anEndedSession_doesNotComeBack_andItsNotificationIsGone() {
        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        SharedAppSessionManager.startAdultSession(context, youtube, AdultSessionDuration.UNTIL_CLOSE)
        assertEquals(
            "$youtube is open for you (Until I Close)",
            shadowOf(notifications.getNotification(SharedAppSessionManager.ADULT_SESSION_NOTIF_ID)).contentTitle
        )
        assertEquals(youtube, SharedAppSessionManager.endAdultSession(context))
        assertNull(notifications.getNotification(SharedAppSessionManager.ADULT_SESSION_NOTIF_ID))
        processDies()
        assertNull(SharedAppSessionManager.getActiveAdultSession(context))
    }

    @Test
    fun aSessionCoversOnlyTheAppItWasOpenedFor() {
        SharedAppSessionManager.startAdultSession(context, "webgame:m.youtube.com", AdultSessionDuration.MIN_30)
        assertEquals(SharedGateDecision.ALLOW_ADULT_UNCOUNTED, decision("webgame:youtu.be"))
        assertEquals(SharedGateDecision.SHOW_CHOOSER, decision(youtube))
        assertEquals(SharedGateDecision.SHOW_CHOOSER, decision("com.spotify.music"))
    }

    @Test
    fun sharedMode_followsThePinUntilTheOwnerChooses_andIsOffOnAChildPhone() {
        assertFalse(SharedAppSessionManager.isSharedModeActive(context))
        ParentCommandEngine.setLocalParentPin(context, "482913")
        assertTrue(SharedAppSessionManager.isSharedModeActive(context))
        SharedAppSessionManager.setSharedModeEnabled(context, false)
        assertFalse(SharedAppSessionManager.isSharedModeActive(context))
        SharedAppSessionManager.setSharedModeEnabled(context, true)
        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
        assertFalse(SharedAppSessionManager.isSharedModeActive(context))
    }

    @Test
    fun startingEndingAndCheckingAtTheSameTime_neverThrowsOrLeavesASession() {
        val pool = Executors.newFixedThreadPool(6)
        val targets = listOf(youtube, "com.spotify.music", "webgame:youtube.com")
        val now = SystemClock.elapsedRealtime()
        val jobs = List(6) { n ->
            pool.submit {
                repeat(3_000) { i ->
                    val target = targets[i % targets.size]
                    when (n) {
                        0 -> SharedAppSessionManager.startAdultSession(null, target, AdultSessionDuration.UNTIL_LOCK, now)
                        1 -> SharedAppSessionManager.endAdultSession(null)
                        2 -> SharedAppSessionManager.startChildCountedSession(target, 5, now)
                        3 -> SharedAppSessionManager.onForegroundChanged(null, setOf("com.android.launcher"), nowElapsedMs = now + i * 40_000L)
                        4 -> SharedAppSessionManager.onScreenOff(null)
                        else -> SharedAppSessionManager.evaluateSharedTarget(true, target, 60_000L, false, now)
                    }
                }
            }
        }
        try {
            jobs.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        SharedAppSessionManager.onScreenOff(null)
        for (target in targets) assertEquals(SharedGateDecision.SHOW_CHOOSER, decision(target))
    }
}

package com.omnimonitor.app.core.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TimeRequestNotificationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shown get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        OmniNotificationRouter.timeRequestActionProvider = null
    }

    private fun post(sequence: Long, peer: String, issuedAt: Long, minutes: Int = 15) =
        OmniNotificationRouter.postTimeRequestWithActions(app, sequence, minutes, "Homework done", peer, issuedAt)

    @Test
    fun theSameSequence_fromAnotherChildOrANewPairing_isShown() {
        assertTrue(post(1, "anna", 1_000))
        assertTrue(post(1, "ben", 1_000))
        assertTrue(post(1, "anna", 2_000))
        assertFalse("a repeat of the same request", post(1, "anna", 1_000))
        assertEquals(3, shown.size)
    }

    @Test
    fun manyRequests_doNotMakeARecentOneNewAgain() {
        for (i in 0L..256L) post(i, "carl", 1)
        assertFalse(post(256, "carl", 1))
    }

    @Test
    fun buttonsOfNeighbouringRequests_areSeparate() {
        val codes = mutableListOf<Int>()
        val senders = mutableSetOf<String>()
        OmniNotificationRouter.timeRequestActionProvider =
            OmniNotificationRouter.TimeRequestActionProvider { context, _, _, requestCode, peerId ->
                senders += peerId
                codes += requestCode
                PendingIntent.getBroadcast(context, requestCode, Intent("approve"), PendingIntent.FLAG_IMMUTABLE)
            }
        for (i in 1L..5L) post(i, "dora", i)
        assertEquals(10, codes.toSet().size)
        assertEquals(setOf("dora"), senders)
    }

    @Test
    fun theModule_declaresThePermissionsItsCodeNeeds() {
        val declared = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        assertTrue(declared.containsAll(listOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.USE_BIOMETRIC)))
    }

    private fun warn(key: String) =
        OmniNotificationRouter.post(app, NotificationTier.P2_HEADS_UP, key, "Title", "Body", "dashboard")

    @Test
    fun aHiddenMessage_doesNotStartTheCooldown() {
        OmniNotificationRouter.ensureChannels(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        repeat(2) { assertEquals(PostResult.BLOCKED, warn("hidden")) }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(PostResult.BLOCKED, warn("hidden"))
        shadowOf(manager).setNotificationsEnabled(true)

        // Only this kind of message is switched off.
        manager.getNotificationChannel(NotificationTier.P2_HEADS_UP.channelId).importance = NotificationManager.IMPORTANCE_NONE
        assertEquals(PostResult.BLOCKED, warn("hidden"))
        assertTrue(OmniNotificationRouter.canShow(app, NotificationTier.P1_ACTION_REQUIRED))
        manager.getNotificationChannel(NotificationTier.P2_HEADS_UP.channelId).importance = NotificationManager.IMPORTANCE_DEFAULT

        assertEquals(PostResult.SHOWN, warn("hidden"))
        assertEquals(PostResult.COOLDOWN, warn("hidden"))
        assertEquals(1, shown.size)
    }
}

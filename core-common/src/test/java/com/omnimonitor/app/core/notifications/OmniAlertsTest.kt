package com.omnimonitor.app.core.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneId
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
@Config(sdk = [34], application = Application::class)
class OmniAlertsTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val utc = ZoneId.of("UTC")
    private val minute = 60_000L
    private val noon = 20_000L * 86_400_000L + 12 * 60 * minute
    private val night = noon + 11 * 60 * minute
    private var wantsQuiet = false
    private val quiet = AlertChannel("q", "Quiet", NotificationManager.IMPORTANCE_LOW)
    private val loud = AlertChannel("l", "Loud", NotificationManager.IMPORTANCE_HIGH, quiet = quiet, quietHoursOn = { wantsQuiet })

    @Before
    fun setUp() = shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    private fun post(at: Long, key: String = "k", cooldown: Long = 30 * minute, perHour: Int = 0, channel: AlertChannel = loud) =
        OmniAlerts.post(context, AlertSpec(channel, key, "t", "b", "home", cooldownMs = cooldown, maxPerHour = perHour), at, utc)

    @Test
    fun aCooldownSurvivesANewProcess() {
        assertEquals(PostResult.SHOWN, post(noon))
        // What a new process starts from is the stored file alone.
        val stored = context.getSharedPreferences("omni_alert_times", Context.MODE_PRIVATE)
        assertEquals(noon.toString(), stored.getString("k", null))
        assertEquals(PostResult.COOLDOWN, post(noon + 15 * minute))
        assertEquals(PostResult.SHOWN, post(noon + 31 * minute))
        OmniAlerts.forget(context, "k")
        assertEquals(PostResult.SHOWN, post(noon + 32 * minute))
        assertEquals("a clock that was set back", PostResult.SHOWN, post(noon - 600 * minute))
    }

    @Test
    fun anHourlyLimitHolds() {
        val shown = (0 until 59).count { post(noon + it * minute, cooldown = minute, perHour = 5) == PostResult.SHOWN }
        assertEquals(5, shown)
        assertEquals(PostResult.SHOWN, post(noon + 61 * minute, cooldown = minute, perHour = 5))
        assertEquals(PostResult.SHOWN, post(noon + 61 * minute, key = "other", cooldown = minute, perHour = 5))
    }

    @Test
    fun quietHoursUseTheQuietChannel_onlyWhenWanted() {
        fun channel() = manager.activeNotifications.single().notification.channelId
        post(night, key = "a")
        assertEquals("l", channel())
        manager.cancelAll()
        wantsQuiet = true
        post(night, key = "b")
        assertEquals("q", channel())
        manager.cancelAll()
        post(noon + 24 * 60 * minute, key = "c")
        assertEquals("l", channel())
        assertTrue(OmniAlerts.isQuietHour(6 * 60 * minute, utc))
        assertFalse(OmniAlerts.isQuietHour(7 * 60 * minute, utc))
    }

    @Test
    fun aBlockedChannelIsReported_andStartsNoCooldown() {
        loud.ensure(context)
        manager.getNotificationChannel("l").importance = NotificationManager.IMPORTANCE_NONE
        assertEquals(PostResult.BLOCKED, post(noon))
        manager.getNotificationChannel("l").importance = NotificationManager.IMPORTANCE_HIGH
        assertEquals(PostResult.SHOWN, post(noon + minute))
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(PostResult.BLOCKED, post(noon + 60 * minute))
    }

    @Test
    fun theStoreDoesNotGrowWithoutEnd() {
        repeat(600) { OmniAlerts.shouldNotify(context, "k$it", minute, noon + it) }
        assertTrue(context.getSharedPreferences("omni_alert_times", Context.MODE_PRIVATE).all.size <= 512)
        assertFalse("the newest are kept", OmniAlerts.shouldNotify(context, "k599", minute, noon + 700))
    }

    @Test
    fun everyAppWideChannelHasItsOwnId() =
        assertEquals(CoreChannels.ALL.size, CoreChannels.ALL.map { it.id }.toSet().size)
}

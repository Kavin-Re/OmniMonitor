package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Android 12: no network clock exists, which is also what a newer phone sees after an offline restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class TrustedTimeClockTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    @Before
    fun setUp() {
        online(false)
        restart(1)
    }

    private fun restart(boot: Int) = Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, boot)

    private fun online(on: Boolean, autoTime: Boolean = true) {
        Settings.Global.putInt(context.contentResolver, Settings.Global.AUTO_TIME, if (autoTime) 1 else 0)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        if (on) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    private fun read(elapsed: Long, wall: Long) =
        TrustedTimeClock.now(elapsedRealtimeMs = elapsed, wallClockUtcMs = wall, context = context)

    private fun cycle(utc: Long) = LockPolicyEngine.computeCycleKey(utc, "UTC", 4)

    @Test
    fun offlineRestartWithTheDateMovedForward_doesNotStartANewCycle() {
        read(hour, now)
        restart(2)
        val moved = read(30_000L, now + 24 * hour)
        assertEquals(cycle(now), cycle(moved.trustedUtcMs))
        assertTrue(moved.clockTamperSuspected)
        // Waiting does not help either: time only moves as fast as it really passes.
        val waited = read(30_000L + hour, now + 26 * hour).trustedUtcMs
        assertTrue(waited - (now + 30_000L + hour) in 0L..60_000L)
    }

    @Test
    fun ordinaryRestart_isAcceptedWithoutNetwork() {
        read(hour, now)
        restart(2)
        val after = read(40_000L, now + 3 * 60_000L)
        assertEquals(now + 3 * 60_000L, after.trustedUtcMs)
        assertFalse(after.clockTamperSuspected)
    }

    @Test
    fun aLongRunningPhone_remembersItsLatestTimeAcrossARestart() {
        read(hour, now)
        for (i in 1..10) read(hour + i * hour, now + i * hour)
        restart(2)
        assertEquals(now + 10 * hour + 60_000L, read(20_000L, now + 10 * hour + 60_000L).trustedUtcMs)
    }

    @Test
    fun backOnline_theSystemClockIsTrustedAgain_onlyWhileItIsAutomatic() {
        read(hour, now)
        restart(2)
        read(30_000L, now + 24 * hour)
        online(true, autoTime = false)
        assertEquals(cycle(now), cycle(read(40_000L, now + 24 * hour).trustedUtcMs))
        online(true, autoTime = true)
        assertEquals(now + 24 * hour, read(50_000L, now + 24 * hour).trustedUtcMs)
    }

    @Test
    fun anAuthenticatorCodeStillWorks_andProvesTheTime() {
        read(hour, now)
        restart(2)
        val real = now + 9 * hour
        // The phone was off overnight, so the trusted time is behind until something proves the real one.
        val held = read(20_000L, real).trustedUtcMs
        assertEquals(now + 20_000L, held)
        assertEquals(real, TrustedTimeClock.codeCheckTime(held, wallClockUtcMs = real))
        TrustedTimeClock.confirmAtLeast(context, real, elapsedRealtimeMs = 21_000L)
        assertEquals(real + 1_000L, read(22_000L, real + 1_000L).trustedUtcMs)
        assertEquals(held, TrustedTimeClock.codeCheckTime(held, wallClockUtcMs = real))
    }
}

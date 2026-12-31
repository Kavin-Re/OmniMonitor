package com.omnimonitor.app.core.monitoring

import android.content.Context
import android.os.StatFs
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.diagnostics.CapabilityState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MonitorTaskTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var shizuku: (Boolean) -> Unit = {}
    private val runtime = MonitorRuntime(context) { shizuku = it }

    private fun failures(state: CapabilityState = CapabilityState.AVAILABLE, vpnRules: Boolean = false, dbError: String? = null): Set<FailureCode> {
        val names = listOf("UsageStats & UsageEvents", "Notification Listener", "UID_TETHERING Accounting", "System Logcat (READ_LOGS)")
        return runtime.runFailureDetectors(names.map { diagnostic(it, state) }, vpnRules, false, dbError).map { it.code }.toSet()
    }

    private fun diagnostic(name: String, state: CapabilityState) = ApiDiagnosticItem(name = name, category = "", state = state, detail = "")

    @Test
    fun eachDetectorReportsItsOwnFailure() {
        ShadowStatFs.registerStats(android.os.Environment.getDataDirectory(), 1_000_000, 900_000, 900_000)
        assertTrue(StatFs(android.os.Environment.getDataDirectory().path).availableBytes > 512L * 1024 * 1024)
        assertEquals(emptySet<FailureCode>(), failures())
        assertEquals(
            setOf(
                FailureCode.USAGE_ACCESS_REVOKED, FailureCode.NOTIFICATION_LISTENER_UNBOUND,
                FailureCode.NETWORK_STATS_RESTRICTED, FailureCode.READ_LOGS_RESTRICTED
            ),
            failures(CapabilityState.RESTRICTED)
        )
        assertEquals(setOf(FailureCode.VPN_TUNNEL_REVOKED), failures(vpnRules = true))
        assertEquals(setOf(FailureCode.DATABASE_ERROR), failures(dbError = "disk image is malformed"))
        ShadowStatFs.registerStats(android.os.Environment.getDataDirectory(), 1_000_000, 10, 10)
        assertEquals(setOf(FailureCode.LOW_RESOURCE_PRESSURE), failures())
    }

    @Test
    fun shizukuCountsAsAliveAgainAfterARestart() {
        shizuku(false)
        assertTrue(runtime.shizukuBinderDied)
        shizuku(true)
        assertFalse(runtime.shizukuBinderDied)
    }
}

package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchBOneUiPolicyTest {

    @Test
    fun samsungLauncherAndDeviceCare_onlyMatchSensitiveOmniMonitorTargets() {
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.sec.android.app.launcher",
                "OmniMonitor Uninstall App info"
            )
        )
        assertFalse(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.sec.android.app.launcher",
                "Home screen Settings"
            )
        )
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.samsung.android.lool",
                "Device care Sleeping apps OmniMonitor"
            )
        )
        assertFalse(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.samsung.android.lool",
                "Device care Storage 45 GB free"
            )
        )
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                "com.android.settings",
                "App info Force stop Uninstall"
            )
        )
    }
}

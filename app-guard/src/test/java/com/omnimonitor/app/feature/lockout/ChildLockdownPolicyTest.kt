package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildLockdownPolicyTest {
    @Test
    fun childRoleCannotSwitchToAdultOrSoloWithoutParentAuth_andNeverWhenDeviceOwner() {
        assertFalse(ChildModePolicy.canSwitchRole(DeviceRole.CHILD_MANAGED, DeviceRole.ADULT_PARENT, isDeviceOwner = false, parentAuthGranted = false))
        assertTrue(ChildModePolicy.canSwitchRole(DeviceRole.CHILD_MANAGED, DeviceRole.ADULT_PARENT, isDeviceOwner = false, parentAuthGranted = true))
        assertFalse(ChildModePolicy.canSwitchRole(DeviceRole.CHILD_MANAGED, DeviceRole.STANDALONE, isDeviceOwner = true, parentAuthGranted = true))
    }

    @Test
    fun sensitiveSettingsPagesAreDetected_whileWifiSettingsStayAccessible() {
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "App info OmniMonitor Force stop Uninstall"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Accessibility Services"))
        assertTrue(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Date & time"))
        assertFalse(ChildModePolicy.isSensitiveSettingsPage("com.android.settings", "Wi-Fi Internet Network"))
    }
}

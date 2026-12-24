package com.omnimonitor.app.feature.lockout

object ChildModePolicy {
    private val SENSITIVE_SETTINGS_KEYWORDS = listOf(
        "omnimonitor",
        "accessibility",
        "usage access",
        "device admin",
        "restricted settings",
        "date & time",
        "developer options",
        "usb debugging"
    )

    fun isChildRestricted(role: DeviceRole, isDeviceOwner: Boolean): Boolean {
        return isDeviceOwner || role == DeviceRole.CHILD_MANAGED
    }

    fun canSwitchRole(
        currentRole: DeviceRole,
        targetRole: DeviceRole,
        isDeviceOwner: Boolean,
        parentAuthGranted: Boolean
    ): Boolean {
        if (isDeviceOwner && targetRole != DeviceRole.CHILD_MANAGED) return false
        if (currentRole == DeviceRole.CHILD_MANAGED && targetRole != DeviceRole.CHILD_MANAGED) {
            return parentAuthGranted
        }
        return true
    }

    fun isSensitiveSettingsPage(packageName: String, windowText: String): Boolean {
        if (packageName != "com.android.settings") return false
        val lower = windowText.lowercase()
        return SENSITIVE_SETTINGS_KEYWORDS.any { it in lower }
    }
}

package com.omnimonitor.app.feature.lockout

object ChildModePolicy {
    private val SENSITIVE_SETTINGS_KEYWORDS = listOf(
        "omnimonitor",
        "omniguard",
        "accessibility",
        "usage access",
        "device admin",
        "restricted settings",
        "date & time",
        "developer options",
        "usb debugging",
        "secure folder",
        "dual messenger",
        "uninstall",
        "force stop",
        "private space",
        "multiple users",
        "display over other apps",
        "special app access",
        "reset options",
        "erase all data",
        "battery optimization",
        "clear storage",
        "clear data",
        "manage space",
        "accessibility shortcut"
    )

    private val PACKAGE_INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller"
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
        val lower = windowText.lowercase()
        val isSelfAppLabel = "omnimonitor" in lower || "omniguard" in lower
        if (packageName == "com.samsung.android.securefolder") return true
        if (packageName in PACKAGE_INSTALLER_PACKAGES) {
            return isSelfAppLabel
        }
        if (packageName == "com.sec.android.app.launcher") {
            return isSelfAppLabel &&
                ("uninstall" in lower || "remove" in lower || "app info" in lower || "disable" in lower)
        }
        if (packageName == "com.samsung.android.lool") {
            return isSelfAppLabel && (
                "sleeping" in lower ||
                    "deep sleeping" in lower ||
                    "battery" in lower ||
                    "background" in lower ||
                    "unrestricted" in lower ||
                    "restricted" in lower
                )
        }
        if (packageName != "com.android.settings" &&
            packageName != "com.miui.securitycenter" &&
            packageName != "com.miui.apppredict" &&
            packageName != "com.oplus.safecenter" &&
            packageName != "com.coloros.safecenter"
        ) return false
        if (isSelfAppLabel && ("notification" in lower || "notifications" in lower)) {
            return false
        }
        return SENSITIVE_SETTINGS_KEYWORDS.any { it in lower }
    }
}

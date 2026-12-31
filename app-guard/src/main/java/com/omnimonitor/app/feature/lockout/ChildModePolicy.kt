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

    /** Any of these next to our own name means the page can stop or remove the guard. */
    private val DESTRUCTIVE_KEYWORDS = listOf(
        "force stop",
        "uninstall",
        "clear data",
        "clear storage"
    )

    /** Whole word only, so "notifications are disabled" does not count. */
    private val DISABLE_WORD = Regex("\\bdisable\\b")

    /** App info screens. The class name is the same in every system language. */
    private val APP_INFO_CLASS_MARKERS = listOf("InstalledAppDetails", "AppInfoDashboard")

    /**
     * The App info action row (Open / Uninstall / Force stop) in AOSP Settings, SettingsLib and One UI.
     * Notification pages do not have these buttons.
     */
    private val APP_INFO_ACTION_VIEW_IDS = setOf(
        "button1", "button2", "button3", "button4",
        "left_button", "right_button",
        "force_stop_button", "uninstall_button"
    )

    /**
     * Screens that can weaken the guard, by class name, which is the same in every language.
     * Makers keep the AOSP names for screens opened directly. Screens opened from inside Settings share one
     * class, "SubSettings", and are recognised by their title instead.
     */
    private val SENSITIVE_CLASS_MARKERS = listOf(
        // AOSP, also used by One UI, HyperOS and ColorOS
        "AccessibilitySettingsActivity", "AccessibilityDetailsSettingsActivity",
        "UsageAccessSettingsActivity", "DeviceAdminSettingsActivity", "DeviceAdminAdd",
        "DateTimeSettingsActivity", "DevelopmentSettingsDashboardActivity", "DevelopmentSettingsActivity",
        "UserSettingsActivity", "OverlaySettingsActivity", "HighPowerApplicationsActivity",
        "SpecialAccessSettingsActivity", "PrivateSpace",
        // HyperOS security app: autostart and app permissions
        "AutoStartManagementActivity", "PermissionsEditorActivity", "AppPermissionsEditorActivity",
        // ColorOS startup manager
        "StartupAppListActivity"
    )

    /** AOSP string resources that title those screens, read in the phone's language. A maker may lack some. */
    val SENSITIVE_TITLE_RESOURCES = listOf(
        "accessibility_settings", "usage_access", "usage_access_title", "manage_device_admin", "date_and_time",
        "date_and_time_settings_title", "development_settings_title", "user_settings_title",
        "system_alert_window_settings", "special_access", "reset_dashboard_title", "main_clear_title", "high_power_apps"
    )

    /** Settings string resources behind the destructive actions, used to read them in the current language. */
    val DESTRUCTIVE_STRING_RESOURCES = listOf(
        "force_stop",
        "uninstall_text",
        "disable_text",
        "clear_user_data_text"
    )

    private val PACKAGE_INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    /** On a shared phone Device Owner only protects the app: the owner is an adult who uses the phone too. */
    fun isChildRestricted(
        role: DeviceRole,
        isDeviceOwner: Boolean,
        sharedPhoneOnly: Boolean = com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY
    ): Boolean = role == DeviceRole.CHILD_MANAGED || (isDeviceOwner && !sharedPhoneOnly)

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

    /**
     * [activityClass] is the class of the window that is open, [viewIds] the resource names on it, and
     * [localizedDestructiveTerms] the labels of [DESTRUCTIVE_STRING_RESOURCES] in the phone's language.
     * They let the check work when the page text is not English.
     */
    fun isSensitiveSettingsPage(
        packageName: String,
        windowText: String,
        activityClass: String? = null,
        viewIds: Set<String> = emptySet(),
        localizedDestructiveTerms: Set<String> = emptySet(),
        screenTitle: String? = null,
        localizedSensitiveTitles: Set<String> = emptySet()
    ): Boolean {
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
            packageName != SelfProtectionPolicy.SAMSUNG_ACCESSIBILITY &&
            packageName != "com.miui.securitycenter" &&
            packageName != "com.miui.apppredict" &&
            packageName != "com.oplus.safecenter" &&
            packageName != "com.coloros.safecenter"
        ) return false
        if (APP_INFO_CLASS_MARKERS.any { activityClass.orEmpty().contains(it, ignoreCase = true) }) return true
        if (isSelfAppLabel) {
            // Checked before the notification exemption: our App info page lists a "Notifications" row too.
            val destructive = DESTRUCTIVE_KEYWORDS.any { it in lower } ||
                DISABLE_WORD.containsMatchIn(lower) ||
                localizedDestructiveTerms.any { it.isNotBlank() && it.lowercase() in lower } ||
                // "android:id/button1" is the OK button of any dialog, so only the page's own ids count.
                viewIds.any { !it.startsWith("android:") && it.substringAfterLast('/') in APP_INFO_ACTION_VIEW_IDS }
            if (destructive) return true
            if ("notification" in lower) return false
        }
        if (SENSITIVE_CLASS_MARKERS.any { activityClass.orEmpty().contains(it, ignoreCase = true) }) return true
        // The whole title, because the main Settings list shows the same words as rows.
        if (!screenTitle.isNullOrBlank() && localizedSensitiveTitles.any { it.equals(screenTitle.trim(), ignoreCase = true) }) return true
        return SENSITIVE_SETTINGS_KEYWORDS.any { it in lower }
    }
}

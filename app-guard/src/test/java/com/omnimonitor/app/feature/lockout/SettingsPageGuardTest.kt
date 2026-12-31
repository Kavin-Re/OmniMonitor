package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPageGuardTest {
    private val settings = "com.android.settings"

    @Test
    fun ownAppInfoPage_isBlockedEvenThoughItListsNotifications() {
        for (action in listOf("Force stop", "Uninstall", "Disable", "Clear data", "Clear storage")) {
            assertTrue(action, ChildModePolicy.isSensitiveSettingsPage(settings, "OmniGuard Open $action Notifications Permissions"))
        }
    }

    @Test
    fun ownNotificationPage_staysOpen() {
        assertFalse(ChildModePolicy.isSensitiveSettingsPage(settings, "OmniGuard notifications Allow notifications"))
        assertFalse(ChildModePolicy.isSensitiveSettingsPage(settings, "OmniGuard notifications are disabled"))
    }

    @Test
    fun appInfoClass_isBlockedInAnyLanguage() {
        for (cls in listOf(
            "com.android.settings.applications.InstalledAppDetails",
            "com.android.settings.applications.InstalledAppDetailsTop",
            "com.android.settings.applications.appinfo.AppInfoDashboardFragment"
        )) {
            assertTrue(cls, ChildModePolicy.isSensitiveSettingsPage(settings, "OmniGuard Forzar detención", activityClass = cls))
        }
    }

    @Test
    fun localizedActions_areBlocked_whenTheClassIsGeneric() {
        val generic = "com.android.settings.SubSettings"
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "OmniGuard Notificaciones notifications FORZAR DETENCIÓN", generic,
                localizedDestructiveTerms = setOf("Forzar detención", "Desinstalar")
            )
        )
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "OmniGuard notifications ज़बरदस्ती रोकें", generic,
                localizedDestructiveTerms = setOf("ज़बरदस्ती रोकें")
            )
        )
    }

    @Test
    fun actionRowIds_areBlocked_butADialogOkButtonIsNot() {
        assertTrue(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "OmniGuard notifications", viewIds = setOf("com.android.settings:id/button3")
            )
        )
        assertFalse(
            ChildModePolicy.isSensitiveSettingsPage(
                settings, "OmniGuard notifications", viewIds = setOf("android:id/button1", "android:id/title")
            )
        )
    }

    @Test
    fun otherPackages_areNotAffected() {
        assertFalse(ChildModePolicy.isSensitiveSettingsPage("com.example.app", "OmniGuard Force stop"))
    }
}

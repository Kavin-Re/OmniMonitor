package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelfProtectionPolicyTest {
    private val own = OwnLabels("OmniGuard Shared", "OmniGuard Browser & Settings Guard", "OmniGuard Notification & Media Guard")
    private val everything = HeldAccess(admin = true, usage = true, overlay = true, listener = true, unrestrictedBattery = true)
    private val settings = SelfProtectionPolicy.SETTINGS
    private val installer = "com.google.android.packageinstaller"

    private val spanish = mapOf(
        "force_stop" to "Forzar detención",
        "remove_device_admin" to "Desactivar esta app de administración del dispositivo",
        "permit_usage_access" to "Permitir acceso al uso",
        "permit_draw_overlay" to "Permitir mostrar sobre otras apps",
        "notification_access_detail_switch" to "Permitir acceso a las notificaciones",
        "manager_battery_usage_allow_background_usage_title" to "Permitir uso en segundo plano",
        "accessibility_service_primary_switch_title" to "Usar %1\$s",
        "development_settings_title" to "Opciones para desarrolladores",
        "uninstall_application_text" to "¿Quieres desinstalar esta app?",
        "install_confirm_question_update" to "¿Quieres actualizar esta app?",
        "reboot_safemode_title" to "Reiniciar en modo seguro"
    )

    private fun surface(
        pkg: String, text: String, title: String = "", cls: String = "", held: HeldAccess = everything,
        words: Map<String, String> = spanish, ids: Set<String> = emptySet()
    ) = SelfProtectionPolicy.surfaceOf(
        SystemPage(pkg, text, title, cls, ids), own,
        SystemTermsReader { _, name -> words[name] }.termsFor(pkg, own.accessibilityService), held
    )

    @Test
    fun ownPages_areRecognisedInAnotherLanguage() {
        // Android 14+ draws App info with Compose, so there is no class or view id to go by.
        val spa = "com.android.settings.spa.SpaActivity"
        assertEquals(GuardSurface.APP_INFO, surface(settings, "OmniGuard Shared Desinstalar Forzar detención", cls = spa))
        assertEquals(
            GuardSurface.DEVICE_ADMIN,
            surface(settings, "OmniGuard Shared Desactivar esta app de administración del dispositivo")
        )
        assertEquals(GuardSurface.SPECIAL_ACCESS, surface(settings, "OmniGuard Shared Permitir acceso al uso"))
        assertEquals(GuardSurface.SPECIAL_ACCESS, surface(settings, "OmniGuard Shared Permitir mostrar sobre otras apps"))
        assertEquals(GuardSurface.SPECIAL_ACCESS, surface(settings, "OmniGuard Shared Permitir uso en segundo plano"))
        assertEquals(
            GuardSurface.SPECIAL_ACCESS,
            surface(settings, "${own.notificationListener} Permitir acceso a las notificaciones")
        )
        assertEquals(GuardSurface.ACCESSIBILITY, surface(settings, "Usar ${own.accessibilityService} Atajo"))
        assertEquals(GuardSurface.DEVELOPER_OPTIONS, surface(settings, "Depuración por USB", title = "Opciones para desarrolladores"))
        assertEquals(GuardSurface.UNINSTALL, surface(installer, "OmniGuard Shared ¿Quieres desinstalar esta app?"))
        assertEquals(GuardSurface.SAFE_MODE, surface("android", "Reiniciar en modo seguro ¿Quieres reiniciar?"))
    }

    @Test
    fun ownPages_areRecognisedByClass_whenNoLabelCanBeRead() {
        fun known(cls: String, pkg: String = settings) = surface(pkg, "OmniGuard Shared", cls = cls, words = emptyMap())
        assertEquals(GuardSurface.APP_INFO, known("com.android.settings.applications.InstalledAppDetails"))
        assertEquals(GuardSurface.DEVICE_ADMIN, known("com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"))
        assertEquals(GuardSurface.UNINSTALL, known("com.android.packageinstaller.UninstallerActivity", installer))
        assertEquals("nothing tells what it does", GuardSurface.INSTALLER_PAGE, known("android.app.AlertDialog", installer))
    }

    @Test
    fun launcherDialog_isBlocked_butTheHomeScreenIsNot() {
        val launcher = "com.sec.android.app.launcher"
        assertEquals(GuardSurface.UNINSTALL, surface(launcher, "Uninstall OmniGuard Shared?", cls = "android.app.AlertDialog"))
        assertNull(surface(launcher, "OmniGuard Shared Uninstall Chess", cls = "com.sec.android.app.launcher.Launcher"))
    }

    @Test
    fun shortcutChooser_isBlocked() {
        assertEquals(GuardSurface.ACCESSIBILITY, surface("android", "TalkBack ${own.accessibilityService}"))
    }

    @Test
    fun otherAppsAndLists_stayOpen() {
        assertNull(surface(settings, "Chess Desinstalar Forzar detención"))
        assertNull(surface(installer, "Chess ¿Quieres desinstalar esta app?"))
        assertNull(surface(settings, "All apps Chess OmniGuard Shared Maps"))
        assertNull(surface(settings, "TalkBack ${own.accessibilityService} Select to Speak", title = "Accessibility"))
        assertNull(surface(settings, "Wi-Fi Bluetooth Apps"))
        assertNull(surface("com.example.chat", "OmniGuard Shared Forzar detención"))
    }

    @Test
    fun anUpdateOfOmniGuard_isAllowed() {
        assertNull(surface(installer, "OmniGuard Shared ¿Quieres actualizar esta app?", cls = "com.android.packageinstaller.PackageInstallerActivity"))
    }

    @Test
    fun pagesStayOpen_untilThereIsSomethingToLose() {
        val none = HeldAccess()
        assertNull(surface(settings, "OmniGuard Shared Permitir acceso al uso", held = none))
        assertNull(surface(settings, "OmniGuard Shared", cls = "com.android.settings.DeviceAdminAdd", held = none))
        assertNull(surface(settings, "${own.notificationListener} Permitir acceso a las notificaciones", held = none))
    }

    @Test
    fun deviceOwner_leavesDeveloperOptionsAndSafeModeToAndroid() {
        val owner = everything.copy(deviceOwner = true)
        assertNull(surface(settings, "", title = "Opciones para desarrolladores", held = owner))
        assertNull(surface("android", "Reiniciar en modo seguro", held = owner))
    }

    @Test
    fun securityAndPrivacy_cardsAboutOmniGuardAreClosed_andPermissionPromptsStayOpen() {
        val own = OwnLabels("OmniGuard", "OmniGuard Browser & Settings Guard", "OmniGuard Notification & Media Guard")
        val held = HeldAccess(admin = true, usage = true, overlay = true, listener = true, unrestrictedBattery = true)
        val german = SystemTerms(
            fullAccessCard = setOf("App mit vollem Gerätezugriff prüfen"),
            notificationAccessCard = setOf("App mit Zugriff auf Benachrichtigungen prüfen")
        )
        fun look(text: String, terms: SystemTerms = SystemTerms(), now: HeldAccess = held) = SelfProtectionPolicy.surfaceOf(
            SystemPage("com.google.android.permissioncontroller", text), own, terms, now
        )
        val card = "Review app with access to your notifications OmniGuard Remove access See more options"
        assertEquals(GuardSurface.SPECIAL_ACCESS, look(card))
        assertEquals("nothing to take away", null, look(card, now = held.copy(listener = false)))
        assertEquals(null, look("Review app with access to your notifications Smartwatch Remove access"))
        assertEquals(GuardSurface.SPECIAL_ACCESS, look("${german.notificationAccessCard.first()} OmniGuard Zugriff entfernen", german))
        assertEquals(GuardSurface.ACCESSIBILITY, look("Review app with full device access ${own.accessibilityService} Remove access"))
        assertEquals(GuardSurface.ACCESSIBILITY, look("${german.fullAccessCard.first()} ${own.accessibilityService}", german))
        for (prompt in listOf(
            "Allow OmniGuard to make and manage phone calls? Allow Don't allow",
            "Allow OmniGuard to send you notifications? Allow Don't allow",
            "Allow Chess to take pictures and record video? While using the app Only this time Don't allow"
        )) assertEquals(prompt, null, look(prompt, german))
    }
}

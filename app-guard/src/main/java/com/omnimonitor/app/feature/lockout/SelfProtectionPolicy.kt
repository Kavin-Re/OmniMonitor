package com.omnimonitor.app.feature.lockout

/** A system page or dialog that could remove or weaken OmniGuard. */
enum class GuardSurface(/** Shown to whoever opened the page, often a child. So it never tells what the page could do to OmniGuard. */ val explanation: String) {
    UNINSTALL("Changes to OmniGuard need the parent's PIN or code."),
    DEVICE_ADMIN("This page belongs to OmniGuard and is protected."),
    ADMIN_LIST("This page needs the parent's PIN or code."),
    APP_INFO("OmniGuard's app info page is protected."),
    ACCESSIBILITY("This accessibility page is protected."),
    SPECIAL_ACCESS("OmniGuard's permissions are protected."),
    SAFE_MODE("Safe mode is for a parent on this phone."),
    DEVELOPER_OPTIONS("Developer options are protected on this phone."),
    CHILD_SETTINGS("These settings are protected by a parent."),

    /** Every page of Settings, after device admin was turned off without the PIN. */
    LOCKDOWN("Settings needs the parent's PIN or code right now."),

    /** Every page of Settings for a while, after a protected page was opened. */
    TIME_OUT("Settings is taking a short break. A parent can open it with the PIN."),

    /** Every page of Settings, when the owner chose that. */
    SETTINGS_PIN("Settings needs the parent's PIN or code on this phone.");

    /** Nobody opens these pages often or by accident, so opening one starts the break. */
    val startsTimeOut: Boolean
        get() = this == UNINSTALL || this == DEVICE_ADMIN || this == ADMIN_LIST || this == APP_INFO ||
            this == ACCESSIBILITY || this == SPECIAL_ACCESS

    /** A single tap there can remove OmniGuard, so the page is left at once instead of only being covered. */
    val isLeftAtOnce: Boolean get() = this == UNINSTALL || this == DEVICE_ADMIN
}

/** One window on screen. Windows are judged one by one, so words from two apps are never mixed. */
data class SystemPage(
    val packageName: String,
    val text: String,
    val title: String = "",
    val activityClass: String = "",
    val viewIds: Set<String> = emptySet()
)

/** The names under which OmniGuard appears on system pages. */
data class OwnLabels(val app: String, val accessibilityService: String, val notificationListener: String)

/** Labels that system apps use, read from those apps in the phone's language. An empty set means unknown. */
data class SystemTerms(
    val forceStop: Set<String> = emptySet(),
    val uninstall: Set<String> = emptySet(),
    val install: Set<String> = emptySet(),
    val removeAdmin: Set<String> = emptySet(),
    val usageSwitch: Set<String> = emptySet(),
    val overlaySwitch: Set<String> = emptySet(),
    val listenerSwitch: Set<String> = emptySet(),
    val batterySwitch: Set<String> = emptySet(),
    /** "Use %1$s" with our service's name filled in. */
    val serviceSwitch: Set<String> = emptySet(),
    val developerTitle: Set<String> = emptySet(),
    val safeModeTitle: Set<String> = emptySet(),
    /** Titles of the cards in "Security & privacy" with a "Remove access" button. */
    val fullAccessCard: Set<String> = emptySet(),
    val notificationAccessCard: Set<String> = emptySet(),
    val adminListTitle: Set<String> = emptySet(),
    /** Buttons and rows that lead to a protected page. */
    val leadsToPage: Set<String> = emptySet()
)

/** What OmniGuard holds now. A page can only take away what is there, so pages for setting it up stay open. */
data class HeldAccess(
    val deviceOwner: Boolean = false,
    val admin: Boolean = false,
    val usage: Boolean = false,
    val overlay: Boolean = false,
    val listener: Boolean = false,
    val unrestrictedBattery: Boolean = false
)

/**
 * Recognises the pages that act on OmniGuard itself. Lists that merely mention it, and the same pages of other apps,
 * stay open, because an adult uses this phone too.
 */
object SelfProtectionPolicy {
    const val SYSTEM = "android"
    const val SETTINGS = "com.android.settings"

    /** One UI keeps the accessibility pages, with the switch of each service, in an app of their own. */
    const val SAMSUNG_ACCESSIBILITY = "com.samsung.accessibility"

    const val PERMISSION_CONTROLLER = "com.android.permissioncontroller"

    /** Permission prompts, and "Security & privacy" since Android 13. */
    val PERMISSION_APPS = setOf(PERMISSION_CONTROLLER, "com.google.android.permissioncontroller")

    /**
     * What Android shows above "OK" after somebody tapped Deactivate. That dialog has no other mark: it names neither
     * the page nor the app as it is called on this phone.
     */
    const val ADMIN_WARNING = "This is protected by a parent. It can be changed in OmniGuard with the PIN."

    val INSTALLERS = setOf(
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller", "com.miui.packageinstaller"
    )

    /** Launchers that show their own uninstall dialog. The others open the package installer. */
    val LAUNCHERS_WITH_DIALOG = setOf("com.sec.android.app.launcher", "com.miui.home")

    val SETTINGS_APPS = setOf(
        SETTINGS, SAMSUNG_ACCESSIBILITY, "com.miui.securitycenter", "com.oplus.safecenter",
        "com.coloros.safecenter", "com.samsung.android.lool"
    ) + PERMISSION_APPS

    val WATCHED = INSTALLERS + LAUNCHERS_WITH_DIALOG + SETTINGS_APPS + SYSTEM

    private val APP_INFO_CLASSES = listOf("InstalledAppDetails", "AppInfoDashboard", "ApplicationsDetailsActivity")
    private val COVERED_CLASSES = APP_INFO_CLASSES +
        listOf("DeviceAdminAdd", "DeviceAdminSettings", "AccessibilityDetailsSettings", "SpaActivity")
    private val APP_INFO_BUTTON_IDS = setOf("force_stop_button", "uninstall_button", "left_button", "right_button", "button3")

    fun surfaceOf(page: SystemPage, own: OwnLabels, terms: SystemTerms, held: HeldAccess): GuardSurface? = when (page.packageName) {
        SYSTEM -> systemDialog(page, own, terms, held)
        in INSTALLERS -> installer(page, own, terms)
        in LAUNCHERS_WITH_DIALOG -> launcherDialog(page, own, terms)
        in SETTINGS_APPS -> settingsPage(page, own, terms, held)
        else -> null
    }

    private fun systemDialog(page: SystemPage, own: OwnLabels, terms: SystemTerms, held: HeldAccess): GuardSurface? = when {
        !held.deviceOwner && page.shows(terms.safeModeTitle) -> GuardSurface.SAFE_MODE
        // "Choose features to use with the accessibility button": ticking our service there makes it a one-tap off switch.
        page.shows(own.accessibilityService) -> GuardSurface.ACCESSIBILITY
        else -> null
    }

    /** True for Android's dialog that updates OmniGuard. A child's phone may open it too. */
    fun isOwnUpdate(page: SystemPage, own: OwnLabels, terms: SystemTerms): Boolean =
        page.packageName in INSTALLERS && page.shows(own.app) && installer(page, own, terms) == null

    private fun installer(page: SystemPage, own: OwnLabels, terms: SystemTerms): GuardSurface? {
        if (!page.shows(own.app)) return null
        val uninstalls = "Uninstall" in page.simpleClass || page.shows(terms.uninstall) || page.shows("uninstall")
        // Android accepts an update only when it is signed with the same key, so it cannot weaken anything.
        val installs = page.simpleClass.startsWith("Install") || page.simpleClass == "PackageInstallerActivity" ||
            page.shows(terms.install)
        return if (installs && !uninstalls) null else GuardSurface.UNINSTALL
    }

    private fun launcherDialog(page: SystemPage, own: OwnLabels, terms: SystemTerms): GuardSurface? {
        // The home screen itself also shows our name, next to whatever menu is open for another app.
        val isDialog = "Dialog" in page.simpleClass || "Uninstall" in page.simpleClass
        val uninstalls = page.shows(terms.uninstall) || page.shows("uninstall") || "Uninstall" in page.simpleClass
        return if (isDialog && uninstalls && page.shows(own.app)) GuardSurface.UNINSTALL else null
    }

    private fun settingsPage(page: SystemPage, own: OwnLabels, terms: SystemTerms, held: HeldAccess): GuardSurface? {
        if (page.showsOwnService(own, terms)) return GuardSurface.ACCESSIBILITY
        if (page.title.trim().equals("reset accessibility settings", ignoreCase = true)) return GuardSurface.ACCESSIBILITY
        if (held.listener && page.shows(own.notificationListener) &&
            (page.shows(terms.listenerSwitch) || page.title.isLabel(own.notificationListener))
        ) return GuardSurface.SPECIAL_ACCESS
        // A Device Owner cannot be removed over ADB, so only other phones need this.
        if (!held.deviceOwner &&
            ("DevelopmentSettings" in page.activityClass || terms.developerTitle.any { page.title.isLabel(it) })
        ) return GuardSurface.DEVELOPER_OPTIONS
        if (held.admin) {
            if (page.shows(ADMIN_WARNING)) return GuardSurface.DEVICE_ADMIN
            // The list is one tap away from the page that turns OmniGuard's admin off.
            if ("DeviceAdminSettings" in page.activityClass || terms.adminListTitle.any { page.title.isLabel(it) }) {
                return GuardSurface.ADMIN_LIST
            }
        }
        if (!page.shows(own.app)) return null
        // This card names the app, not the service. The prompts that ask for a permission do not have its title.
        if (held.listener && page.packageName in PERMISSION_APPS &&
            (page.shows(terms.notificationAccessCard) || page.shows("Review app with access to your notifications"))
        ) return GuardSurface.SPECIAL_ACCESS
        return when {
            held.admin && (page.simpleClass == "DeviceAdminAdd" || page.shows(terms.removeAdmin)) -> GuardSurface.DEVICE_ADMIN
            held.admin && page.shows(terms.adminListTitle) -> GuardSurface.ADMIN_LIST
            APP_INFO_CLASSES.any { it in page.activityClass } || page.shows(terms.forceStop) || page.shows("force stop") ||
                page.viewIds.any { !it.startsWith("android:") && it.substringAfterLast('/') in APP_INFO_BUTTON_IDS } ->
                GuardSurface.APP_INFO
            held.usage && page.shows(terms.usageSwitch) ||
                held.overlay && page.shows(terms.overlaySwitch) ||
                held.unrestrictedBattery && page.shows(terms.batterySwitch) -> GuardSurface.SPECIAL_ACCESS
            else -> null
        }
    }

    /**
     * After device admin was turned off without the PIN. Permission prompts of other apps stay open, and so do the
     * page that asks for the screen lock and the empty home screen that Android shows while it starts.
     */
    fun isClosedInLockdown(page: SystemPage): Boolean = when {
        page.packageName in PERMISSION_APPS -> "SafetyCenter" in page.activityClass
        page.packageName !in SETTINGS_APPS -> false
        else -> page.simpleClass != "FallbackHome" && !page.simpleClass.startsWith("Confirm")
    }

    /** Judged by its name alone, so that it is covered before anything on it was read. */
    fun isClosedByName(page: SystemPage): Boolean =
        isClosedInLockdown(page) || page.packageName in INSTALLERS && "Uninstall" in page.activityClass

    /** Pages that are often ours. They are covered until they were read. */
    fun isCoveredWhileRead(packageName: String, activityClass: String): Boolean = when (packageName) {
        in INSTALLERS -> "Uninstall" in activityClass
        in PERMISSION_APPS -> "SafetyCenter" in activityClass
        in SETTINGS_APPS -> COVERED_CLASSES.any { it in activityClass }
        else -> false
    }

    /** True when the tapped button or row opens a protected page. The cover is then up before that page is. */
    fun leadsToProtectedPage(texts: List<String>, own: OwnLabels, terms: SystemTerms): Boolean = texts.any { text ->
        text.isLabel(own.app) || text.isLabel(own.accessibilityService) || text.isLabel(own.notificationListener) ||
            (terms.leadsToPage + terms.adminListTitle + terms.removeAdmin).any { text.isLabel(it) }
    }

    /** The page of the service itself, not the list of all services, which other people need for TalkBack. */
    private fun SystemPage.showsOwnService(own: OwnLabels, terms: SystemTerms): Boolean =
        shows(own.accessibilityService) && (
            title.isLabel(own.accessibilityService) ||
                shows(terms.serviceSwitch) ||
                "AccessibilityDetailsSettings" in activityClass ||
                shows("Remove access") ||
                shows("Review app with full device access") ||
                shows(terms.fullAccessCard) ||
                "SafetyCenter" in activityClass
            )

    private val SystemPage.simpleClass: String get() = activityClass.substringAfterLast('.').substringAfterLast('$')

    private fun String.isLabel(label: String) = label.isNotBlank() && trim().equals(label.trim(), ignoreCase = true)

    private fun SystemPage.shows(label: String): Boolean =
        label.isNotBlank() && (text.contains(label, ignoreCase = true) || title.contains(label, ignoreCase = true))

    private fun SystemPage.shows(labels: Set<String>): Boolean = labels.any { shows(it) }
}

/** Reads [SystemTerms] from the installed system apps. Names that a maker removed are left out. */
class SystemTermsReader(private val read: (packageName: String, resource: String) -> String?) {
    fun termsFor(packageName: String, serviceLabel: String): SystemTerms {
        fun terms(vararg names: String) = names.mapNotNull { read(packageName, it) }.map(::plain).filter { it.length > 1 }.toSet()
        return when (packageName) {
            SelfProtectionPolicy.SYSTEM -> SystemTerms(safeModeTitle = terms("reboot_safemode_title"))
            in SelfProtectionPolicy.INSTALLERS -> SystemTerms(
                uninstall = terms(
                    "uninstall_application_title", "uninstall_update_title", "uninstall_application_text",
                    "uninstall_application_text_current_user_clone_profile", "uninstall_update_text"
                ),
                install = terms("install_confirm_question", "install_confirm_question_update", "installing", "install_done")
            )
            in SelfProtectionPolicy.LAUNCHERS_WITH_DIALOG -> SystemTerms(uninstall = terms("uninstall_drop_target_label", "uninstall"))
            in SelfProtectionPolicy.PERMISSION_APPS -> SystemTerms(
                fullAccessCard = terms("accessibility_access_reminder_notification_title"),
                notificationAccessCard = terms("notification_listener_reminder_notification_title")
            )
            else -> SystemTerms(
                forceStop = terms("force_stop"),
                removeAdmin = terms("remove_device_admin", "remove_and_uninstall_device_admin"),
                usageSwitch = terms("permit_usage_access"),
                overlaySwitch = terms("permit_draw_overlay"),
                listenerSwitch = terms("notification_access_detail_switch"),
                batterySwitch = terms("manager_battery_usage_allow_background_usage_title"),
                serviceSwitch = listOfNotNull(read(packageName, "accessibility_service_primary_switch_title"))
                    .filter { "%1\$s" in it }.map { plain(it.replace("%1\$s", serviceLabel)) }.toSet(),
                developerTitle = terms("development_settings_title"),
                adminListTitle = terms("manage_device_admin", "select_device_admin_msg"),
                leadsToPage = terms("uninstall_text")
            )
        }
    }

    private fun plain(text: String): String = text.replace(Regex("<[^>]+>"), "").trim()
}

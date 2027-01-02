package com.omnimonitor.app.feature.lockout

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources

/**
 * Reads the labels of Android's own apps by their resource names.
 *
 * Google ships several of these apps under a name of its own, such as com.google.android.packageinstaller, while the
 * resources inside keep the name from Android's source, com.android.packageinstaller. A lookup under the app's name then
 * finds nothing, and without a label a harmless page looks like any other.
 */
object SystemStrings {
    private const val INSTALLER = "com.android.packageinstaller"

    /** The first byte of the ids that belong to an app itself. Android's own start with 0x01. */
    private const val APP_RESOURCES = 0x7f

    fun read(packageManager: PackageManager, packageName: String, name: String): String? = runCatching {
        if (packageName == SelfProtectionPolicy.SYSTEM) return@runCatching find(Resources.getSystem(), listOf(packageName), name)
        val resources = packageManager.getResourcesForApplication(packageName)
        find(resources, resourcePackages(resources, packageManager.getApplicationInfo(packageName, 0)), name)
    }.getOrNull()

    fun find(resources: Resources, resourcePackages: List<String>, name: String): String? = resourcePackages.firstNotNullOfOrNull { owner ->
        runCatching { resources.getIdentifier(name, "string", owner).takeIf { it != 0 }?.let(resources::getString) }.getOrNull()
    }

    /** All names under which the resources of [app] may be found, the most likely first. */
    fun resourcePackages(resources: Resources, app: ApplicationInfo): List<String> {
        val declared = listOf(app.labelRes, app.icon, app.theme, app.descriptionRes, app.logo, app.banner)
            .filter { it ushr 24 == APP_RESOURCES }
            .mapNotNull { id -> runCatching { resources.getResourcePackageName(id) }.getOrNull() }
        val known = when (app.packageName) {
            in SelfProtectionPolicy.INSTALLERS -> INSTALLER
            in SelfProtectionPolicy.PERMISSION_APPS -> SelfProtectionPolicy.PERMISSION_CONTROLLER
            else -> null
        }
        return (listOf(app.packageName) + declared + listOfNotNull(known)).distinct()
    }
}

package com.omnimonitor.app.core.monitoring

import android.content.Context
import android.provider.Settings
import com.omnimonitor.app.telemetry.privacy.AppPrivacyReport
import com.omnimonitor.app.telemetry.privacy.PrivacyAuditor

/**
 * Tracks installed package inventory incrementally across boots using
 * PackageManager.getChangedPackages(sequenceNumber) + Settings.Global.BOOT_COUNT.
 */
class PackageInventoryRepository(private val context: Context) {
    private val auditor = PrivacyAuditor(context)
    private var lastSequenceNumber: Int = 0
    private var lastBootCount: Int = -1
    private var cachedReports: List<AppPrivacyReport> = emptyList()

    @Synchronized
    fun getOrRefreshInventory(forceFull: Boolean = false): List<AppPrivacyReport> {
        val currentBootCount = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }

        // Sequence numbers reset across reboots
        if (currentBootCount != lastBootCount || cachedReports.isEmpty() || forceFull) {
            lastBootCount = currentBootCount
            val changed = runCatching { context.packageManager.getChangedPackages(0) }.getOrNull()
            lastSequenceNumber = changed?.sequenceNumber ?: 0
            cachedReports = auditor.auditInstalledApps()
            return cachedReports
        }

        val changed = runCatching { context.packageManager.getChangedPackages(lastSequenceNumber) }.getOrNull()
        if (changed != null && changed.packageNames.isNotEmpty()) {
            lastSequenceNumber = changed.sequenceNumber
            cachedReports = auditor.auditInstalledApps()
        }
        return cachedReports
    }
}

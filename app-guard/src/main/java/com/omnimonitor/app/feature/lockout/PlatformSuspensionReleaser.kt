package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.dao.LockDao
import com.omniguard.app.PrivilegedShellExecutor

/** Releases through Device Owner when the app has it, otherwise through root or Shizuku. */
internal class PlatformSuspensionReleaser(
    private val context: Context,
    private val dao: LockDao
) : SuspensionReleaser {
    override fun isAvailable(): Boolean =
        DeviceOwnerEnforcer.isDeviceOwner(context) || PrivilegedShellExecutor.isAvailable()

    override suspend fun unsuspend(packageName: String, userSerial: Int): Boolean =
        if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
            DeviceOwnerEnforcer.suspendPackagesNative(context, listOf(packageName), false).isEmpty()
        } else {
            LockoutEnforcer.unsuspendPackageWithJournal(dao, packageName, userSerial, "runtime", PrivilegedShellExecutor)
        }
}

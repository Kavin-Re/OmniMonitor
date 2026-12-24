package com.omnimonitor.app.feature.lockout

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager

object DeviceOwnerEnforcer {
    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return runCatching { dpm.isDeviceOwnerApp(context.packageName) }.getOrDefault(false)
    }

    fun applyChildHardening(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        return runCatching {
            dpm.setUninstallBlocked(admin, context.packageName, true)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            true
        }.getOrDefault(false)
    }

    fun suspendPackagesNative(context: Context, packages: List<String>, suspended: Boolean): List<String> {
        if (!isDeviceOwner(context) || packages.isEmpty()) return packages
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return packages
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        val safePkgs = packages.filter { !ProtectedPackageGuard.checkPackage(context, it).isProtected }
        if (safePkgs.isEmpty()) return emptyList()
        return runCatching {
            dpm.setPackagesSuspended(admin, safePkgs.toTypedArray(), suspended).toList()
        }.getOrDefault(safePkgs)
    }

    fun releaseChildHardening(context: Context, clearDeviceOwner: Boolean = false): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        return runCatching {
            dpm.setUninstallBlocked(admin, context.packageName, false)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            if (clearDeviceOwner) {
                @Suppress("DEPRECATION")
                dpm.clearDeviceOwnerApp(context.packageName)
            }
            true
        }.getOrDefault(false)
    }
}

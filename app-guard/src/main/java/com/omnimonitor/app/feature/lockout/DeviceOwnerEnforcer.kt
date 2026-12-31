package com.omnimonitor.app.feature.lockout

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager
import java.security.MessageDigest
import java.security.SecureRandom

enum class DeviceOwnerTier {
    UNINSTALL_GUARD_ONLY,
    FULL_KIOSK_CHILD
}

object DeviceOwnerEnforcer {
    /** The class keeps its own package in every flavor, so a shorthand relative to the application id is wrong. */
    fun provisioningCommand(context: Context): String =
        "adb shell dpm set-device-owner " +
            ComponentName(context, OmniDeviceAdminReceiver::class.java).flattenToString()

    private const val PREFS = "omnimonitor_do_prefs"
    private const val KEY_TIER = "do_tier"
    private const val KEY_BG_SALT = "master_bg_salt"
    private const val KEY_BG_HASH = "master_bg_hash"

    fun getTier(context: Context): DeviceOwnerTier {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TIER, null)
        return DeviceOwnerTier.entries.firstOrNull { it.name == raw } ?: DeviceOwnerTier.UNINSTALL_GUARD_ONLY
    }

    fun setTier(context: Context, tier: DeviceOwnerTier) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TIER, tier.name).apply()
    }

    fun setMasterBreakGlassCode(context: Context, code: String) {
        val trimmed = code.trim()
        require(trimmed.length >= 8) { "Master Break-Glass code must be >= 8 characters" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val hashHex = hashWithSalt(salt, trimmed)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BG_SALT, saltHex)
            .putString(KEY_BG_HASH, hashHex)
            .apply()
    }

    fun hasMasterBreakGlassCode(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return !prefs.getString(KEY_BG_HASH, null).isNullOrBlank()
    }

    fun verifyMasterBreakGlassCode(context: Context, candidate: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saltHex = prefs.getString(KEY_BG_SALT, null) ?: return false
        val expectedHex = prefs.getString(KEY_BG_HASH, null) ?: return false
        val salt = saltHex.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
        if (salt.size != 16) return false
        val actualHex = hashWithSalt(salt, candidate.trim())
        return MessageDigest.isEqual(
            actualHex.toByteArray(Charsets.US_ASCII),
            expectedHex.toByteArray(Charsets.US_ASCII)
        )
    }

    private fun hashWithSalt(salt: ByteArray, code: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(salt)
        md.update(code.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return runCatching { dpm.isDeviceOwnerApp(context.packageName) }.getOrDefault(false)
    }

    fun applyChildHardening(
        context: Context,
        tier: DeviceOwnerTier = getTier(context),
        hasRecoveryOrPairing: Boolean = true
    ): Boolean {
        if (!isDeviceOwner(context)) return false
        if (tier == DeviceOwnerTier.FULL_KIOSK_CHILD && !hasRecoveryOrPairing) {
            return false
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        return runCatching {
            dpm.setUninstallBlocked(admin, context.packageName, true)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                dpm.setUserControlDisabledPackages(admin, listOf(context.packageName))
            }
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            if (tier == DeviceOwnerTier.FULL_KIOSK_CHILD) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN)
                if (android.os.Build.VERSION.SDK_INT >= 35) {
                    runCatching { dpm.addUserRestriction(admin, "no_add_private_profile") }
                }
                runCatching {
                    dpm.setSystemUpdatePolicy(
                        admin,
                        android.app.admin.SystemUpdatePolicy.createWindowedInstallPolicy(120, 300)
                    )
                }
            }
            setTier(context, tier)
            true
        }.getOrDefault(false)
    }

    fun suspendPackagesNative(context: Context, packages: List<String>, suspended: Boolean): List<String> {
        if (!isDeviceOwner(context) || packages.isEmpty()) return packages
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return packages
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        // Releasing is always allowed: an app that became protected after it was suspended must not stay suspended.
        val safePkgs = if (suspended) {
            packages.filter { !ProtectedPackageGuard.checkPackage(context, it).isProtected }
        } else packages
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
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                dpm.setUserControlDisabledPackages(admin, emptyList())
            }
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_VPN)
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                runCatching { dpm.clearUserRestriction(admin, "no_add_private_profile") }
            }
            runCatching { dpm.setSystemUpdatePolicy(admin, null) }
            if (clearDeviceOwner) {
                @Suppress("DEPRECATION")
                dpm.clearDeviceOwnerApp(context.packageName)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * F-06: Enables or disables Android grayscale Wind-Down (`accessibility_display_daltonizer_enabled`).
     */
    fun setGrayscaleWindDown(
        context: Context,
        enabled: Boolean,
        executor: com.omnimonitor.app.core.shizuku.ShellCommandExecutor? = com.omniguard.app.PrivilegedShellExecutor
    ): Boolean {
        val enabledVal = if (enabled) "1" else "0"
        if (isDeviceOwner(context)) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            if (dpm != null) {
                val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
                val ok = runCatching {
                    dpm.setSecureSetting(admin, "accessibility_display_daltonizer_enabled", enabledVal)
                    if (enabled) {
                        dpm.setSecureSetting(admin, "accessibility_display_daltonizer", "0")
                    }
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        if (executor != null) {
            val (c1, _) = executor.run("settings put secure accessibility_display_daltonizer_enabled $enabledVal")
            if (enabled) {
                executor.run("settings put secure accessibility_display_daltonizer 0")
            }
            return c1 == 0
        }
        return false
    }
}

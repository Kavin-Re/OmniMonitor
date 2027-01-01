package com.omnimonitor.app.feature.lockout

import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdatePolicy
import android.content.ComponentName
import android.content.Context
import android.os.Build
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
    private const val KEY_BLOCK_DEBUGGING = "block_debugging"
    private const val KEY_BG_SALT = "master_bg_salt"
    private const val KEY_BG_HASH = "master_bg_hash"

    fun getTier(context: Context): DeviceOwnerTier {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TIER, null)
        return DeviceOwnerTier.entries.firstOrNull { it.name == raw } ?: DeviceOwnerTier.UNINSTALL_GUARD_ONLY
    }

    fun setTier(context: Context, tier: DeviceOwnerTier) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TIER, tier.name).commit()
    }

    /**
     * The owner's choice on a shared phone with Device Owner. Off unless chosen: without USB debugging, a computer
     * cannot help any more when something goes wrong, and only a factory reset is left.
     */
    fun isDebuggingBlocked(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BLOCK_DEBUGGING, false)

    /** Returns false, and changes nothing, when Android refuses. */
    fun setDebuggingBlocked(context: Context, blocked: Boolean): Boolean {
        if (!isDeviceOwner(context)) return false
        val full = getTier(context) == DeviceOwnerTier.FULL_KIOSK_CHILD
        val done = runCatching {
            val dpm = policyManager(context)
            if (blocked) dpm.addUserRestriction(admin(context), UserManager.DISALLOW_DEBUGGING_FEATURES)
            else if (!full) dpm.clearUserRestriction(admin(context), UserManager.DISALLOW_DEBUGGING_FEATURES)
        }.isSuccess
        if (done) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BLOCK_DEBUGGING, blocked).commit()
        }
        return done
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

    /** True when this app cannot be uninstalled or force stopped, as far as Device Owner decides that. */
    fun isHardened(context: Context): Boolean = isDeviceOwner(context) && runCatching {
        policyManager(context).isUninstallBlocked(admin(context), context.packageName)
    }.getOrDefault(false)

    /** An adult uses a shared phone too, so only a child's phone may lose the factory reset, debugging and VPN pages. */
    fun effectiveTier(
        requested: DeviceOwnerTier,
        sharedPhoneOnly: Boolean = com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY
    ): DeviceOwnerTier = if (sharedPhoneOnly) DeviceOwnerTier.UNINSTALL_GUARD_ONLY else requested

    /**
     * Full lockdown also blocks the factory reset, so it needs a way back: pass [hasUnlockPath] only when a PIN,
     * code or paired phone exists. Every rule is applied on its own, so one a maker refuses does not stop the rest.
     */
    fun applyChildHardening(
        context: Context,
        tier: DeviceOwnerTier = getTier(context),
        hasUnlockPath: Boolean = ParentCommandEngine.hasLocalParentPin(context) ||
            ParentCommandEngine.getPairedSecretBase32(context) != null,
        sharedPhoneOnly: Boolean = com.omniguard.app.BuildConfig.SHARED_PHONE_ONLY
    ): Boolean {
        if (!isDeviceOwner(context)) return false
        val effective = effectiveTier(tier, sharedPhoneOnly)
        val full = effective == DeviceOwnerTier.FULL_KIOSK_CHILD
        if (full && !hasUnlockPath) return false
        val dpm = policyManager(context)
        val admin = admin(context)
        val guarded = runCatching { dpm.setUninstallBlocked(admin, context.packageName, true) }.isSuccess
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Keeps what is already protected, for example by a later version of this app.
            runCatching {
                dpm.setUserControlDisabledPackages(
                    admin, (dpm.getUserControlDisabledPackages(admin) + context.packageName).distinct()
                )
            }
        }
        runCatching { dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT) }
        // Going back from full lockdown lifts what only full lockdown sets.
        for (restriction in fullLockdownRestrictions()) runCatching {
            val chosen = restriction == UserManager.DISALLOW_DEBUGGING_FEATURES && isDebuggingBlocked(context)
            if (full || chosen) dpm.addUserRestriction(admin, restriction) else dpm.clearUserRestriction(admin, restriction)
        }
        runCatching {
            dpm.setSystemUpdatePolicy(admin, if (full) SystemUpdatePolicy.createWindowedInstallPolicy(120, 300) else null)
        }
        // The web filter may have been turned on before this app became the Device Owner.
        val filter = com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.config(context)
        if (filter.dnsSinkholeMode && filter.gamingDomainPackEnabled) syncSinkholeHardening(context, true)
        if (guarded) setTier(context, effective)
        return guarded
    }

    private fun fullLockdownRestrictions(): List<String> = listOfNotNull(
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_APPS_CONTROL,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_CONFIG_VPN,
        "no_add_private_profile".takeIf { Build.VERSION.SDK_INT >= 35 }
    )

    private fun policyManager(context: Context) = context.getSystemService(DevicePolicyManager::class.java)

    private fun admin(context: Context) = SelfProtection.adminComponent(context)

    /** Returns the packages that were not changed, including protected ones that are never suspended. */
    fun suspendPackagesNative(context: Context, packages: List<String>, suspended: Boolean): List<String> {
        if (!isDeviceOwner(context) || packages.isEmpty()) return packages
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return packages
        val admin = ComponentName(context, OmniDeviceAdminReceiver::class.java)
        // Releasing is always allowed: an app that became protected after it was suspended must not stay suspended.
        val safePkgs = if (suspended) {
            packages.filter { !ProtectedPackageGuard.checkPackage(context, it).isProtected }
        } else packages
        val skipped = packages - safePkgs.toSet()
        if (safePkgs.isEmpty()) return skipped
        return skipped + runCatching {
            dpm.setPackagesSuspended(admin, safePkgs.toTypedArray(), suspended).toList()
        }.getOrDefault(safePkgs)
    }

    /**
     * Lifts every rule. With [clearDeviceOwner] it also gives up Device Owner, but only after every app that it
     * suspended runs again: Android does not undo that itself, and no other app is able to.
     */
    fun releaseChildHardening(context: Context, clearDeviceOwner: Boolean = false): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = policyManager(context)
        val admin = admin(context)
        if (clearDeviceOwner && !unsuspendEverything(context)) return false
        val lifted = runCatching { dpm.setUninstallBlocked(admin, context.packageName, false) }.isSuccess
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                dpm.setUserControlDisabledPackages(admin, dpm.getUserControlDisabledPackages(admin) - context.packageName)
            }
        }
        for (restriction in fullLockdownRestrictions() + UserManager.DISALLOW_SAFE_BOOT + UserManager.DISALLOW_CONFIG_PRIVATE_DNS) {
            runCatching { dpm.clearUserRestriction(admin, restriction) }
        }
        runCatching { dpm.setAlwaysOnVpnPackage(admin, null, false) }
        runCatching { dpm.setSystemUpdatePolicy(admin, null) }
        setTier(context, DeviceOwnerTier.UNINSTALL_GUARD_ONLY)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_BLOCK_DEBUGGING).commit()
        if (!clearDeviceOwner) return lifted
        @Suppress("DEPRECATION")
        return runCatching { dpm.clearDeviceOwnerApp(context.packageName) }.isSuccess
    }

    private fun unsuspendEverything(context: Context): Boolean {
        val dpm = policyManager(context)
        val admin = admin(context)
        val suspended = context.packageManager.getInstalledApplications(0).map { it.packageName }
            .filter { pkg -> runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false) }
        return suspended.isEmpty() || suspendPackagesNative(context, suspended, false).isEmpty()
    }

    /** Locks Private DNS and sets Always-On VPN (non-lockdown) when the DNS Sinkhole is active under Device Owner. */
    fun syncSinkholeHardening(context: Context, enabled: Boolean) {
        if (!isDeviceOwner(context)) return
        val dpm = policyManager(context)
        val admin = admin(context)
        if (enabled) {
            runCatching { dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
            runCatching { dpm.setAlwaysOnVpnPackage(admin, context.packageName, false) }
        } else {
            runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
            runCatching { dpm.setAlwaysOnVpnPackage(admin, null, false) }
        }
    }

    /** Needs root or Shizuku. Device Owner may not change this setting. */
    fun setGrayscaleWindDown(
        enabled: Boolean,
        executor: com.omnimonitor.app.core.shizuku.ShellCommandExecutor = com.omniguard.app.PrivilegedShellExecutor
    ): Boolean {
        val (exit, _) = executor.run("settings put secure accessibility_display_daltonizer_enabled ${if (enabled) 1 else 0}")
        if (exit == 0 && enabled) executor.run("settings put secure accessibility_display_daltonizer 0")
        return exit == 0
    }
}

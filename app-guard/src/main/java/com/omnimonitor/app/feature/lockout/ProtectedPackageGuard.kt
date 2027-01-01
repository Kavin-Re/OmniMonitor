package com.omnimonitor.app.feature.lockout

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Telephony
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView

data class ProtectionCheckResult(
    val isProtected: Boolean,
    val reason: String? = null
)

object ProtectedPackageGuard {
    val STATIC_CRITICAL_PACKAGES: Set<String> = setOf(
        "com.omnimonitor.app",
        "com.omniguard.app",
        "com.omniguard.shared",
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.incallui",
        "com.android.emergency",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.webview",
        "com.android.webview",
        "moe.shizuku.privileged.api",
        // Common authenticators so user is never locked out of TOTP
        "com.google.android.apps.authenticator2",
        "com.beemdevelopment.aegis",
        "org.fedorahosted.freeotp",
        "org.fedorahosted.freeotpplus",
        "me.jmh.authenticatorpro",
        "com.twofasapp",
        "com.authy.authy",
        "com.bitwarden.authenticator"
    )

    val UNTOUCHED_ESSENTIAL_PREFIXES: List<String> = listOf(
        "com.google.android.deskclock",
        "com.android.deskclock",
        "com.google.android.GoogleCamera",
        "com.android.camera",
        "com.google.android.apps.maps",
        "com.google.android.calendar",
        "com.android.calendar"
    )

    fun isProtectedStatic(
        packageName: String,
        dynamicProtected: Set<String> = emptySet(),
        selfPackage: String = "com.omnimonitor.app"
    ): ProtectionCheckResult {
        if (packageName == selfPackage || packageName in STATIC_CRITICAL_PACKAGES) {
            return ProtectionCheckResult(true, "STATIC_CRITICAL_PACKAGE")
        }
        if (packageName in dynamicProtected) {
            return ProtectionCheckResult(true, "DYNAMIC_SYSTEM_OR_SAFETY_ROLE")
        }
        return ProtectionCheckResult(false, null)
    }

    /** [isGame]: Android says that it is a game. "bank" or "upi" in its name ("stupid") then means nothing. */
    fun isUntouchedEssential(packageName: String, isGame: Boolean = false): Boolean {
        return UNTOUCHED_ESSENTIAL_PREFIXES.any { packageName.startsWith(it) } || !isGame && (
            packageName.contains("bank", ignoreCase = true) ||
                packageName.contains("upi", ignoreCase = true)
            )
    }

    fun shouldYieldOverlayForCallState(callState: Int): Boolean {
        return callState == TelephonyManager.CALL_STATE_RINGING ||
            callState == TelephonyManager.CALL_STATE_OFFHOOK
    }

    fun isCallRinging(callState: Int, audioMode: Int): Boolean =
        callState == TelephonyManager.CALL_STATE_RINGING || audioMode == AudioManager.MODE_RINGTONE

    fun isCallApp(packageName: String?, defaultDialer: String? = null): Boolean =
        packageName != null && (packageName in CALL_APP_PACKAGES || packageName == defaultDialer)

    /** Apps whose full-screen call must stay visible. */
    private val CALL_APP_PACKAGES = setOf(
        "com.google.android.dialer",
        "com.android.dialer",
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.android.incallui",
        "com.android.server.telecom",
        "com.android.phone",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.thoughtcrime.securesms",
        "com.google.android.apps.tachyon",
        "com.google.android.apps.meetings",
        "com.microsoft.teams",
        "us.zoom.videomeetings",
        "com.skype.raider",
        "com.viber.voip",
        "com.facebook.orca"
    )

    fun shouldYieldForCall(
        callState: Int,
        audioMode: Int,
        foregroundPkg: String?,
        defaultDialer: String? = null
    ): Boolean = when {
        shouldYieldOverlayForCallState(callState) -> true
        audioMode == AudioManager.MODE_RINGTONE || audioMode == AudioManager.MODE_IN_CALL -> true
        audioMode == AudioManager.MODE_IN_COMMUNICATION ->
            foregroundPkg != null && (foregroundPkg in CALL_APP_PACKAGES || foregroundPkg == defaultDialer)
        else -> false
    }

    fun collectDynamicProtectedPackages(context: Context): Set<String> {
        val result = mutableSetOf<String>()
        result += context.packageName

        // Default SMS
        runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()?.let { result += it }

        // Default Dialer / RoleManager holders
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                val telecom = context.getSystemService(android.telecom.TelecomManager::class.java)
                telecom?.defaultDialerPackage?.let { result += it }
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    // Home launchers also queried below
                }
            }
        }

        // Launchers (CATEGORY_HOME)
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = context.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved.forEach { info -> info.activityInfo?.packageName?.let { result += it } }
        }

        // Enabled IMEs
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.forEach { it.packageName?.let { pkg -> result += pkg } }
        }

        // Active Device Admins
        runCatching {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            dpm?.activeAdmins?.forEach { result += it.packageName }
        }

        // Enabled Accessibility Services
        runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.forEach { it.resolveInfo?.serviceInfo?.packageName?.let { pkg -> result += pkg } }
        }

        // Current WebView provider
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { WebView.getCurrentWebViewPackage()?.packageName?.let { result += it } }
        }

        return result
    }

    fun checkPackage(context: Context, packageName: String): ProtectionCheckResult {
        val dynamic = collectDynamicProtectedPackages(context)
        return isProtectedStatic(packageName, dynamic, context.packageName)
    }
}

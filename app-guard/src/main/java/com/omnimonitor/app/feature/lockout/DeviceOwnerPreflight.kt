package com.omnimonitor.app.feature.lockout

import android.accounts.AccountManager
import android.content.Context
import android.os.Process
import android.os.UserManager
import android.provider.Settings

/** What this app can see of the conditions that `dpm set-device-owner` checks. */
data class PreflightFacts(
    val mainUser: Boolean,
    val profileCount: Int,
    val usbDebuggingOn: Boolean,
    /** Names of installed apps that can hold accounts. Android does not tell this app whether they do. */
    val accountApps: List<String>
)

/** [ok] is null when only the owner can check it. */
data class PreflightCheck(val ok: Boolean?, val text: String)

object DeviceOwnerPreflight {
    fun read(context: Context): PreflightFacts {
        val pm = context.packageManager
        val authenticators = runCatching { AccountManager.get(context).authenticatorTypes.toList() }.getOrDefault(emptyList())
        return PreflightFacts(
            // Android gives every user a range of 100,000 app ids, and the main user has the first one.
            mainUser = Process.myUid() / 100_000 == 0,
            profileCount = runCatching { context.getSystemService(UserManager::class.java).userProfiles.size }.getOrDefault(1),
            usbDebuggingOn = isUsbDebuggingOn(context),
            accountApps = authenticators.map { it.packageName }.distinct()
                .mapNotNull { runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrNull() }
                .distinct().sorted()
        )
    }

    fun isUsbDebuggingOn(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    }.getOrDefault(false)

    fun checks(facts: PreflightFacts): List<PreflightCheck> = listOfNotNull(
        PreflightCheck(
            facts.mainUser,
            if (facts.mainUser) "OmniGuard runs in the phone's main user."
            else "OmniGuard runs in a second user or profile. Install it in the main user."
        ),
        PreflightCheck(
            if (facts.profileCount > 1) false else null,
            if (facts.profileCount > 1) {
                "Remove the work profile, cloned apps or private space. The command fails while one exists."
            } else {
                "No second profile is visible. Other users can be hidden from apps: \"adb shell pm list users\" must show one line."
            }
        ),
        PreflightCheck(
            null,
            "Remove every account in Settings for the setup. You can add them again afterwards. " +
                "Android does not let OmniGuard see them." +
                if (facts.accountApps.isEmpty()) "" else " Apps that may hold one: ${facts.accountApps.joinToString()}."
        ),
        PreflightCheck(
            facts.usbDebuggingOn,
            if (facts.usbDebuggingOn) "USB debugging is on. Turn it off when you are done."
            else "Turn on USB debugging in Developer options and connect a computer."
        )
    )

    /** What the messages of the command mean, for an owner who sees one. */
    val COMMAND_ERRORS = listOf(
        "\"already some accounts\": an account is left. Remove it, restart the phone and try again.",
        "\"already several users\": a profile, a cloned app or a second user is left.",
        "\"Unknown admin\": this version of OmniGuard is not installed for the main user."
    )
}

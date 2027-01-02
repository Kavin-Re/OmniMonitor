package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.pm.PackageInstaller
import android.os.Build
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService

/** Everything between a new installation and a limit that holds, in the order in which Android allows it. */
enum class SetupStep(val title: String, val why: String, val button: String) {
    RESTRICTED(
        "Allow restricted settings",
        "Android refuses the switch for apps installed from a file. On the next page tap the three dots at the top right, " +
            "then \"Allow restricted settings\", and come back.",
        "Open App Info"
    ),
    USAGE("Usage Access", "Without it no minute is counted and nothing is limited.", "Allow Usage Access"),
    /** Early, because one tap is enough and every warning depends on it. */
    NOTIFICATIONS(
        "Notifications", "Without them nobody sees the 5 and 1 minute warnings or that Parent Mode is on.", "Allow Notifications"
    ),
    WATCHER(
        "Websites and settings",
        "Limits websites like YouTube in a browser, and protects OmniGuard's settings. On the next page, switch on OmniGuard.",
        "Open Accessibility"
    ),
    OVERLAY("Display over other apps", "Lets the \"time is up\" screen open in front of a game.", "Allow Display Over Apps"),
    BATTERY("Unrestricted battery", "Otherwise Android stops OmniGuard while the phone is not used.", "Allow Unrestricted Battery"),
    MAKER("Background start on this phone", "", "Open Settings"),
    SERVICE("OmniGuard is not running", "Nothing is counted or limited right now.", "Start It"),
    WEB_FILTER("Web filter", "You turned it on, but it does not filter right now.", "Turn On Web Filter"),
    DEVICE_ADMIN(
        "Protect OmniGuard", "Asks for your PIN before anybody switches OmniGuard off. Android calls this \"device admin\".",
        "Turn On Protection"
    ),
    CALLS(
        "Incoming calls",
        "Pauses a game and its timer while the phone rings. Android calls this \"Phone\". OmniGuard makes no calls and reads no numbers.",
        "Allow"
    ),
    APP_UPDATES(
        "Install app updates",
        "Lets OmniGuard install updates you approve without hunting in Settings.",
        "Allow App Updates"
    ),
    PROOF("Test the lock", "Opens the \"time is up\" screen for a moment to check that it works on this phone.", "Run Test")
}

/** What the plan depends on, read at one moment. */
data class SetupFacts(
    val access: LiveAccess,
    val sdk: Int,
    val manufacturer: String,
    /** Android asks nothing extra for apps from a store. */
    val installedFromFile: Boolean,
    /** Switches the owner went to, which are still off. */
    val refused: Set<SetupStep>,
    val makerDone: Boolean,
    val serviceRunning: Boolean,
    val webFilterWanted: Boolean,
    val webFilterWorking: Boolean,
    val protectsItself: Boolean,
    val watcherForbidden: Boolean,
    val proofDone: Boolean
)

data class SetupPlan(val steps: List<SetupStep>, val open: List<SetupStep>, val note: String?) {
    val next: SetupStep? get() = open.firstOrNull()
    val isVisible: Boolean get() = open.isNotEmpty() || note != null

    /** As in "3 of 9". */
    val position: Int get() = steps.size - open.size + 1

    companion object {
        private val NEEDS_BACKGROUND_START =
            listOf("xiaomi", "redmi", "poco", "samsung", "oneplus", "oppo", "realme", "vivo", "iqoo")

        /** Android 13 guards accessibility for apps from a file, Android 15 also the other switches. */
        private fun isGuarded(step: SetupStep, sdk: Int): Boolean = when (step) {
            SetupStep.WATCHER -> sdk >= 33
            SetupStep.USAGE, SetupStep.OVERLAY, SetupStep.DEVICE_ADMIN -> sdk >= 35
            else -> false
        }

        fun of(facts: SetupFacts): SetupPlan {
            val done = mapOf(
                SetupStep.USAGE to facts.access.usage,
                SetupStep.WATCHER to facts.access.watcher,
                SetupStep.OVERLAY to facts.access.overlay,
                SetupStep.BATTERY to facts.access.unrestrictedBattery,
                SetupStep.MAKER to facts.makerDone,
                SetupStep.SERVICE to facts.serviceRunning,
                SetupStep.NOTIFICATIONS to facts.access.notifications,
                SetupStep.WEB_FILTER to facts.webFilterWorking,
                SetupStep.DEVICE_ADMIN to facts.access.deviceAdmin,
                SetupStep.CALLS to facts.access.phoneCalls,
                SetupStep.APP_UPDATES to facts.access.installPackages,
                SetupStep.PROOF to facts.proofDone
            )
            val wanted = SetupStep.entries.filter { step ->
                when (step) {
                    SetupStep.RESTRICTED -> false
                    SetupStep.WATCHER -> !facts.watcherForbidden
                    SetupStep.MAKER -> NEEDS_BACKGROUND_START.any { it in facts.manufacturer.lowercase() }
                    SetupStep.WEB_FILTER -> facts.webFilterWanted
                    SetupStep.DEVICE_ADMIN -> facts.protectsItself && !facts.access.deviceOwner
                    // Useful, but nothing depends on it, so a "no" is accepted.
                    SetupStep.CALLS -> !facts.access.phoneCalls && step !in facts.refused
                    SetupStep.APP_UPDATES -> !facts.access.installPackages && !facts.access.deviceOwner && step !in facts.refused
                    else -> true
                }
            }
            val isRefused = facts.installedFromFile &&
                wanted.any { it in facts.refused && done[it] == false && isGuarded(it, facts.sdk) }
            val steps = if (isRefused) listOf(SetupStep.RESTRICTED) + wanted else wanted
            val note = AdvancedProtection.WHY_WATCHER_IS_OFF.takeIf { facts.watcherForbidden && !facts.access.watcher }
            return SetupPlan(steps, steps.filter { done[it] != true }, note)
        }

        fun load(context: Context, access: LiveAccess, serviceRunning: Boolean): SetupPlan {
            val live = LocalFirewallVpnService.state.value
            return of(
                SetupFacts(
                    access = access,
                    sdk = Build.VERSION.SDK_INT,
                    manufacturer = Build.MANUFACTURER.orEmpty(),
                    installedFromFile = SetupProgress.isInstalledFromFile(context),
                    refused = SetupProgress.tried(context),
                    makerDone = SetupProgress.isMakerDone(context),
                    serviceRunning = serviceRunning,
                    webFilterWanted = WebFilterWatch.isWanted(live),
                    webFilterWorking = WebFilterWatch.isWorking(live),
                    protectsItself = SelfProtection.isEnabled(context),
                    watcherForbidden = AdvancedProtection.blocksWatcher(context),
                    proofDone = SetupProgress.isProofDone(context)
                )
            )
        }
    }
}

/** What Android cannot tell: which pages the owner already went to, and what they answered. Survives a restart. */
object SetupProgress {
    private const val PREFS = "omni_setup_plan"
    private const val KEY_TRIED = "tried"
    private const val KEY_MAKER_DONE = "maker_done"
    private const val KEY_PROOF_DONE = "proof_done"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun tried(context: Context): Set<SetupStep> = prefs(context).getStringSet(KEY_TRIED, null).orEmpty()
        .mapNotNull { name -> SetupStep.entries.firstOrNull { it.name == name } }.toSet()

    /** Call before a page is opened. A switch that is still off afterwards was refused, or left alone. */
    fun markTried(context: Context, step: SetupStep) {
        prefs(context).edit().putStringSet(KEY_TRIED, tried(context).map { it.name }.toSet() + step.name).commit()
    }

    /** After the restricted settings page the switches get a new chance, instead of leading back to that page. */
    fun onRestrictedPageOpened(context: Context) {
        prefs(context).edit().remove(KEY_TRIED).commit()
    }

    fun isMakerDone(context: Context): Boolean = prefs(context).getBoolean(KEY_MAKER_DONE, false)

    fun setMakerDone(context: Context) = prefs(context).edit().putBoolean(KEY_MAKER_DONE, true).apply()

    fun isProofDone(context: Context): Boolean = prefs(context).getBoolean(KEY_PROOF_DONE, false)

    fun setProofDone(context: Context) = prefs(context).edit().putBoolean(KEY_PROOF_DONE, true).apply()

    /** The guard was stopped, so the answer about the maker's settings was not enough. */
    fun onGuardWasStopped(context: Context) = prefs(context).edit().remove(KEY_MAKER_DONE).remove(KEY_PROOF_DONE).apply()

    fun isInstalledFromFile(context: Context): Boolean = runCatching {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.packageManager.getInstallSourceInfo(context.packageName).packageSource != PackageInstaller.PACKAGE_SOURCE_STORE
    }.getOrDefault(true)
}

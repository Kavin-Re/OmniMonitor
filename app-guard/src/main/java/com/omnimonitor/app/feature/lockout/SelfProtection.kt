package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniAlerts

/**
 * The owner's choice to protect OmniGuard itself: its app info, its device admin entry, its accessibility service and
 * its permissions. It is separate from the phone mode, because the owner of a shared phone is an adult who keeps
 * every other settings page.
 *
 * It only counts while there is a PIN or code to unlock with. Without one nobody could get past it.
 */
object SelfProtection {
    private const val PREFS = "omni_self_protection"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ADMIN_LOST = "admin_lost"
    private const val KEY_WATCHER_LOST = "watcher_lost"
    internal const val KEY_SETTINGS_PIN = "settings_need_pin"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    /** Turn on only when [OwnerAuth.isCredentialConfigured]. Written at once, because the process may be killed next. */
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply {
            if (!enabled) remove(KEY_ADMIN_LOST).remove(KEY_WATCHER_LOST)
        }.commit()
    }

    /** Remembers whether device admin went away without the PIN. */
    fun setAdminLost(context: Context, lost: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ADMIN_LOST, lost).commit()
    }

    /** Remembers whether the accessibility service was switched off without the PIN. */
    fun setWatcherLost(context: Context, lost: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WATCHER_LOST, lost).commit()
    }

    fun isWatcherLost(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WATCHER_LOST, false)

    /** The owner's choice to put all of Android's settings behind the PIN. Off unless they turn it on. */
    fun settingsNeedPin(context: Context): Boolean = isGuarding(context) &&
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SETTINGS_PIN, false)

    fun setSettingsNeedPin(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SETTINGS_PIN, on).commit()
    }

    /** Device admin can lock the phone also when the accessibility service is gone. */
    fun lockThroughAdmin(context: Context) {
        runCatching { context.getSystemService(DevicePolicyManager::class.java).lockNow() }
    }

    /**
     * True after device admin or the accessibility service was turned off without the PIN, until it is on again. Settings then stays closed, because
     * without the admin one page there is enough to stop or remove OmniGuard. The PIN page belongs to OmniGuard itself,
     * so it can always be reached, and it leads straight to turning the missing one on.
     */
    fun isLockedDown(context: Context): Boolean {
        if (!isGuarding(context)) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ADMIN_LOST, false) && !isAdminActive(context) ||
            prefs.getBoolean(KEY_WATCHER_LOST, false) && !UrlBarGamingWatcher.isRunning.value
    }

    /** True on a protected phone and on a child's phone. */
    fun isGuarding(context: Context): Boolean = isEnabled(context) || isChildPhone(context)

    /** True when pages that weaken the guard must be closed right now. */
    fun mustBlock(context: Context): Boolean = isGuarding(context) && !OwnerWindow.isOpen()

    fun isChildPhone(context: Context): Boolean = ChildModePolicy.isChildRestricted(
        ParentCommandEngine.getRole(context), DeviceOwnerEnforcer.isDeviceOwner(context)
    )

    fun adminComponent(context: Context) = ComponentName(context, OmniDeviceAdminReceiver::class.java)

    fun isAdminActive(context: Context): Boolean = runCatching {
        context.getSystemService(DevicePolicyManager::class.java).isAdminActive(adminComponent(context))
    }.getOrDefault(false)

    /** Start this for a result from an activity. Android ignores it when it opens as a new task. */
    fun requestAdminIntent(context: Context): Intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent(context))
        .putExtra(
            DevicePolicyManager.EXTRA_ADD_EXPLANATION,
            "Keeps OmniGuard and its limits on this phone. A parent can change this in OmniGuard with the PIN."
        )

    /**
     * Brings the phone in line with the owner's choice. Safe to call often.
     * Protection ends when the last PIN or code is gone, so that it can never lock everybody out.
     */
    suspend fun reconcile(context: Context, dao: LockDao = AppDatabase.getInstance(context).lockDao()) {
        if (!isEnabled(context)) return
        if (!OwnerAuth.isCredentialConfigured(context, dao)) {
            setEnabled(context, false)
            DeviceOwnerEnforcer.releaseChildHardening(context)
            OwnerAuth.recordEvent(dao, "SELF_PROTECTION_OFF", "No PIN or code is left to unlock with")
            return
        }
        if (DeviceOwnerEnforcer.isDeviceOwner(context) && !DeviceOwnerEnforcer.isHardened(context)) {
            DeviceOwnerEnforcer.applyChildHardening(context)
        }
    }

    /** Setting a Device Owner needs a computer, so it is a clear wish for protection. */
    suspend fun onDeviceOwnerChanged(context: Context, dao: LockDao = AppDatabase.getInstance(context).lockDao()) {
        if (DeviceOwnerEnforcer.isDeviceOwner(context) && OwnerAuth.isCredentialConfigured(context, dao)) {
            setEnabled(context, true)
            reconcile(context, dao)
        }
    }

    /**
     * Turns protection off and lets go of everything Android would keep: suspended apps, Device Owner and device
     * admin. Returns false, and keeps Device Owner, when an app could not be unsuspended: nobody else could do it.
     */
    suspend fun release(context: Context, giveUpAdmin: Boolean): Boolean {
        releasedAtMs = SystemClock.elapsedRealtime()
        val wasEnabled = isEnabled(context)
        setEnabled(context, false)
        val released = if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
            if (giveUpAdmin) GameLockoutCoordinator.releaseAllLocks(context)
            GameLockoutCoordinator.withoutEnforcement {
                DeviceOwnerEnforcer.releaseChildHardening(context, clearDeviceOwner = giveUpAdmin)
            }
        } else {
            if (giveUpAdmin && isAdminActive(context)) {
                runCatching {
                    context.getSystemService(DevicePolicyManager::class.java).removeActiveAdmin(adminComponent(context))
                }.isSuccess
            } else true
        }
        if (!released) setEnabled(context, wasEnabled)
        return released
    }

    @Volatile
    private var releasedAtMs = Long.MIN_VALUE / 2

    /** Android reports the end of device admin a moment after [release]. That report is not tampering. */
    fun wasJustReleased(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        nowElapsedMs - releasedAtMs in 0 until 10_000L

    internal fun resetForTest() {
        releasedAtMs = Long.MIN_VALUE / 2
    }

    /** What to do when protection was weakened without the owner. */
    suspend fun reportTampering(context: Context, eventType: String, title: String, body: String, notificationId: Int) {
        runCatching { OwnerAuth.recordEvent(AppDatabase.getInstance(context).lockDao(), eventType, title) }
        OmniAlerts.post(
            context = context,
            tier = NotificationTier.P1_ACTION_REQUIRED,
            notificationId = notificationId,
            dedupKey = eventType,
            cooldownMs = 120_000L,
            title = title,
            body = body,
            targetRoute = "guard"
        )
    }
}

/**
 * A short time in which the owner may open the guarded system pages. It lives in memory, uses the monotonic clock and
 * ends after [TTL_MS], when the screen turns off, when OmniGuard opens again, or when the owner leaves for another app.
 * Helpers of Android that open on top, such as Play Protect, are no other app: see [SystemHelpers].
 */
object OwnerWindow {
    const val TTL_MS = 2 * 60_000L

    /** While a page is opened again after the PIN, the home screen below it may still report itself. */
    private const val SETTLE_MS = 1_500L

    private data class State(val openedAtMs: Long, val endsOnLeave: Boolean, val staysOpenUntilMs: Long = 0L)

    @Volatile
    private var state: State? = null

    /** Ordinary pages of Settings stay open for longer. This only matters when all of Settings needs the PIN. */
    private const val SETTINGS_TTL_MS = 10 * 60_000L

    @Volatile
    private var settingsState: State? = null

    fun isSettingsOpen(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        settingsState?.let { nowElapsedMs - it.openedAtMs in 0 until SETTINGS_TTL_MS } == true

    /** [endsOnLeave]: false when the owner still has to find the page, for example through the power menu. */
    fun open(endsOnLeave: Boolean, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        // The owner is here, so the break after somebody's attempt is over too.
        TamperTimeout.clear()
        openWithoutPin(endsOnLeave, nowElapsedMs)
    }

    /** For a phone whose protection only starts now. Nobody proved to be the owner. */
    fun openWithoutPin(endsOnLeave: Boolean, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        state = State(nowElapsedMs, endsOnLeave)
        settingsState = state
    }

    fun close() {
        settingsState = null
        state = null
        updateExpectedAtMs = null
        accessibilityOpenedAtMs = null
    }

    @Volatile
    private var updateExpectedAtMs: Long? = null

    @Volatile
    private var accessibilityOpenedAtMs: Long? = null

    /**
     * Android's install question opens now. With the owner at work the pages open as after a PIN. Otherwise only an
     * installer page that cannot be recognised stays open, and one that uninstalls is still closed.
     */
    fun onUpdateQuestion(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (OwnerSession.isActive(nowElapsedMs)) open(endsOnLeave = true, nowElapsedMs)
        updateExpectedAtMs = nowElapsedMs
    }

    fun isUpdateExpected(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean = isRecent(updateExpectedAtMs, nowElapsedMs)

    /** Only the page of the accessibility service, for whoever just turned the service on again there. */
    fun openAccessibility(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        accessibilityOpenedAtMs = nowElapsedMs
    }

    fun isAccessibilityOpen(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        isRecent(accessibilityOpenedAtMs, nowElapsedMs)

    private fun isRecent(sinceMs: Long?, nowElapsedMs: Long) = sinceMs != null && nowElapsedMs - sinceMs in 0 until TTL_MS

    /**
     * The time ran out while the owner was still on the page. It closes, but that is no attempt to get around OmniGuard.
     * Leaving the page or a dark screen forgets this.
     */
    fun ranOut(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        state?.let { it.endsOnLeave && nowElapsedMs - it.openedAtMs in TTL_MS until SETTINGS_TTL_MS } == true

    /** The one way to this app's own page in Android's settings. Without the window, the protection closes that page. */
    fun openAppInfo(context: Context): Boolean {
        open(endsOnLeave = true)
        return startAppInfo(context)
    }

    private fun startAppInfo(context: Context): Boolean = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess

    /** After the PIN. Pages that were left with Home are opened again. The others are still below the PIN page. */
    fun returnTo(activity: android.app.Activity, surface: GuardSurface, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (surface != GuardSurface.LOCKDOWN && !surface.isLeftAtOnce) return
        state = State(nowElapsedMs, endsOnLeave = true, staysOpenUntilMs = nowElapsedMs + SETTLE_MS)
        if (surface == GuardSurface.LOCKDOWN) {
            runCatching {
                activity.startActivity(
                    if (!SelfProtection.isAdminActive(activity)) SelfProtection.requestAdminIntent(activity)
                    else Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        // Settings closes this page at once when it gets a task of its own, or an action that asks to add the admin.
        val opened = surface == GuardSurface.DEVICE_ADMIN && runCatching {
            activity.startActivity(
                Intent().setClassName(SelfProtectionPolicy.SETTINGS, DEVICE_ADMIN_PAGE)
                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, SelfProtection.adminComponent(activity))
            )
        }.isSuccess
        // Uninstall is a button on that page.
        if (!opened) startAppInfo(activity)
    }

    private const val DEVICE_ADMIN_PAGE = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"

    fun isOpen(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        state?.let { nowElapsedMs - it.openedAtMs in 0 until TTL_MS } == true

    fun onLeftForAnotherApp(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        settingsState?.let { if (it.endsOnLeave && nowElapsedMs >= it.openedAtMs + SETTLE_MS) settingsState = null }
        updateExpectedAtMs = null
        accessibilityOpenedAtMs = null
        val open = state ?: return
        if (open.endsOnLeave && nowElapsedMs >= open.staysOpenUntilMs) close()
    }
}

/**
 * Turns the accessibility service back on after somebody turned it off. Android allows this only when the owner
 * granted WRITE_SECURE_SETTINGS from a computer.
 */
object AccessibilityKeeper {
    private const val PREFS = "omni_self_protection"
    private const val KEY_WAS_ON = "watcher_was_on"
    private const val KEY_SEEN_OFF = "watcher_seen_off"
    private const val MAX_PER_HOUR = 5
    private const val START_TIME_MS = 10_000L

    /** Since when the service is switched on without running. */
    private var idleSinceMs: Long? = null

    private val attempts = ArrayDeque<Long>()

    fun grantCommand(context: Context): String =
        "adb shell pm grant ${context.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}"

    fun canRestore(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun wasOn(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WAS_ON, false)

    fun onServiceStarted(context: Context) {
        // Whoever turned it on for the first time is still on its page, which must not close in front of them.
        if (!wasOn(context)) OwnerWindow.openWithoutPin(endsOnLeave = true)
        // The same after it was really switched off. Android also restarts it by itself, and so does this object.
        else if (!wasRestoredByUs() && (SelfProtection.isWatcherLost(context) || prefs(context).getBoolean(KEY_SEEN_OFF, false))) {
            OwnerWindow.openAccessibility()
        }
        SelfProtection.setWatcherLost(context, false)
        noteSwitchedOff(context, false)
        remember(context, true)
    }

    /** An owner who turns the service off with the pages open means it. */
    fun onServiceStopped(context: Context) {
        if (OwnerWindow.isOpen()) remember(context, false)
        // Android also ends the service by itself, and then its switch stays on.
        if (!SelfProtection.mustBlock(context) || !wasOn(context) || isSwitchedOn(context) || AdvancedProtection.blocksWatcher(context)) return
        SelfProtection.setWatcherLost(context, true)
        SelfProtection.lockThroughAdmin(context)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun noteSwitchedOff(context: Context, isOff: Boolean) {
        if (prefs(context).getBoolean(KEY_SEEN_OFF, false) != isOff) prefs(context).edit().putBoolean(KEY_SEEN_OFF, isOff).commit()
    }

    /** Whoever switched it off must not get its page for two minutes, only because it came back by itself. */
    private fun wasRestoredByUs(nowElapsedMs: Long = SystemClock.elapsedRealtime()) =
        attempts.lastOrNull()?.let { nowElapsedMs - it in 0 until START_TIME_MS } == true

    private fun isSwitchedOn(context: Context): Boolean = runCatching {
        val component = ComponentName(context, UrlBarGamingWatcherService::class.java)
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == component }
    }.getOrDefault(true)

    private fun remember(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WAS_ON, on).commit()
    }

    /** Returns true when the service was turned on again. Gives up for an hour if Android keeps turning it off. */
    @Synchronized
    fun restoreIfStopped(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        isWorking: Boolean = UrlBarGamingWatcher.isWorking(context)
    ): Boolean {
        if (wasOn(context) && !isSwitchedOn(context)) noteSwitchedOff(context, true)
        if (!SelfProtection.mustBlock(context) || !wasOn(context) || !canRestore(context)) return false
        if (AdvancedProtection.blocksWatcher(context)) return false // Android would take it away again at once.
        val component = ComponentName(context, UrlBarGamingWatcherService::class.java)
        val resolver = context.contentResolver
        val listed = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').filter { it.isNotBlank() && it != "null" }
        val masterOn = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        val isListed = masterOn && listed.any { ComponentName.unflattenFromString(it) == component }
        if (!isListed || isWorking) idleSinceMs = null
        if (isListed) {
            if (isWorking) return false
            // Android needs a moment to start a service that was just switched on.
            val since = idleSinceMs ?: nowElapsedMs.also { idleSinceMs = it }
            if (nowElapsedMs - since < START_TIME_MS) return false
        }
        while (attempts.isNotEmpty() && nowElapsedMs - attempts.first() >= 60 * 60_000L) attempts.removeFirst()
        // Android starts a crashed service again only after its switch went off and on. The next tick turns it on.
        if (attempts.size >= if (isListed) MAX_PER_HOUR - 1 else MAX_PER_HOUR) return false
        attempts += nowElapsedMs
        return runCatching {
            val others = listed.filter { ComponentName.unflattenFromString(it) != component }
            if (isListed) {
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
                return@runCatching
            }
            Settings.Secure.putString(
                resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + component.flattenToString()).joinToString(":")
            )
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }.isSuccess
    }

    internal fun resetForTest() {
        attempts.clear()
        idleSinceMs = null
    }
}

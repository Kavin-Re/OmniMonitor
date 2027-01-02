package com.omnimonitor.app.feature.lockout

import com.omniguard.app.R
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.omniguard.app.GuardMonitorService
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniAlerts

enum class AdultSessionDuration(val label: String, val durationMs: Long?) {
    UNTIL_CLOSE("Until I Close", null),
    UNTIL_LOCK("Until I Lock", null),
    MIN_15("15m", 15L * 60_000L),
    MIN_30("30m", 30L * 60_000L),
    MIN_60("60m", 60L * 60_000L)
}

enum class SharedGateDecision {
    NOT_SHARED,
    ALLOW_ADULT_UNCOUNTED,
    ALLOW_CHILD_COUNTED,
    SHOW_CHOOSER,
    SHOW_CHOOSER_LOCKED_AT_ZERO
}

data class AdultSessionState(
    val targetKey: String,
    val duration: AdultSessionDuration,
    val startedAtElapsedMs: Long,
    val expiresAtElapsedMs: Long?
)

/**
 * Manages Section 13 Shared App "Adult Session" flow for Shared Phone Mode:
 * YouTube, Spotify, and browser YouTube (youtube.com / m.youtube.com / youtu.be)
 * without blocking the rest of the browser.
 */
object SharedAppSessionManager {
    private const val PREFS = "omnimonitor_adult_session"
    private const val KEY_TARGET = "target_key"
    private const val KEY_DURATION = "duration"
    private const val KEY_STARTED_ELAPSED = "started_elapsed_ms"
    private const val KEY_EXPIRES_ELAPSED = "expires_elapsed_ms"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val KEY_SHARED_MODE_ENABLED = "shared_phone_mode_enabled"
    private const val BRIEF_SWITCH_GRACE_MS = 30_000L
    const val ADULT_SESSION_NOTIF_ID = 9413
    const val CANONICAL_YOUTUBE_WEB_KEY = "webgame:youtube"

    val SHARED_APP_PACKAGES: Set<String> = setOf(
        "com.google.android.youtube",
        "com.spotify.music"
    )

    val SHARED_WEB_DOMAINS: Set<String> = setOf(
        "youtube.com",
        "m.youtube.com",
        "youtu.be",
        "youtube-nocookie.com",
        "yewtu.be",
        "piped.video",
        "invidious.io"
    )

    @Volatile
    private var activeAdultSession: AdultSessionState? = null
    private var adultLeftSinceElapsedMs: Long? = null

    private val activeChildSessions = mutableSetOf<String>()
    private val childLeftSinceElapsedMs = mutableMapOf<String, Long>()
    private val childIntentionExpiresByTarget = mutableMapOf<String, Long>()

    fun setSharedModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHARED_MODE_ENABLED, enabled)
            .apply()
    }

    fun isSharedModeActive(context: Context): Boolean {
        if (ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(KEY_SHARED_MODE_ENABLED)) {
            prefs.getBoolean(KEY_SHARED_MODE_ENABLED, false)
        } else {
            ParentCommandEngine.hasLocalParentPin(context)
        }
    }

    fun canonicalTargetKey(targetKey: String): String {
        if (targetKey.startsWith("webgame:")) {
            val domain = targetKey.removePrefix("webgame:").lowercase()
            if (SHARED_WEB_DOMAINS.any { d -> domain == d || domain.endsWith(".$d") }) {
                return CANONICAL_YOUTUBE_WEB_KEY
            }
        }
        return targetKey
    }

    fun matchesSharedWebDomain(hostOrUrl: String): String? {
        val cleaned = WebAddress.hostOf(hostOrUrl) ?: return null
        return SHARED_WEB_DOMAINS.firstOrNull { cleaned == it }
            ?: SHARED_WEB_DOMAINS.firstOrNull { cleaned.endsWith(".$it") }
    }

    fun isSharedTarget(packageName: String): Boolean {
        if (packageName in SHARED_APP_PACKAGES || packageName == CANONICAL_YOUTUBE_WEB_KEY) return true
        if (packageName.startsWith("webgame:")) {
            val domain = packageName.removePrefix("webgame:").lowercase()
            return SHARED_WEB_DOMAINS.any { d -> domain == d || domain.endsWith(".$d") }
        }
        return false
    }

    @Synchronized
    fun getActiveAdultSession(context: Context? = null, nowElapsedMs: Long = safeElapsedRealtime()): AdultSessionState? {
        if (activeAdultSession == null && context != null) {
            restoreFromPrefs(context)
        }
        val current = activeAdultSession ?: return null
        val expires = current.expiresAtElapsedMs
        if (expires != null && nowElapsedMs >= expires) {
            endAdultSession(context)
            return null
        }
        return current
    }

    @Synchronized
    fun startChildCountedSession(
        targetKey: String,
        intentionMinutes: Int? = null,
        nowElapsedMs: Long = safeElapsedRealtime()
    ) {
        val canonical = canonicalTargetKey(targetKey)
        activeChildSessions.add(canonical)
        if (intentionMinutes != null && intentionMinutes > 0) {
            childIntentionExpiresByTarget[canonical] = nowElapsedMs + (intentionMinutes * 60_000L)
        } else {
            childIntentionExpiresByTarget.remove(canonical)
        }
    }

    @Synchronized
    fun clearChildSession(targetKey: String? = null) {
        if (targetKey == null) {
            activeChildSessions.clear()
            childIntentionExpiresByTarget.clear()
        } else {
            val canonical = canonicalTargetKey(targetKey)
            activeChildSessions.remove(canonical)
            childIntentionExpiresByTarget.remove(canonical)
        }
    }

    @Synchronized
    fun startAdultSession(
        context: Context?,
        targetKey: String,
        duration: AdultSessionDuration,
        nowElapsedMs: Long = safeElapsedRealtime()
    ): AdultSessionState {
        val canonicalKey = canonicalTargetKey(targetKey)
        activeChildSessions.clear()
        childLeftSinceElapsedMs.clear()
        adultLeftSinceElapsedMs = null
        val expiresAt = duration.durationMs?.let { nowElapsedMs + it }
        val state = AdultSessionState(
            targetKey = canonicalKey,
            duration = duration,
            startedAtElapsedMs = nowElapsedMs,
            expiresAtElapsedMs = expiresAt
        )
        activeAdultSession = state
        context?.let {
            it.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TARGET, canonicalKey)
                .putString(KEY_DURATION, duration.name)
                .putLong(KEY_STARTED_ELAPSED, nowElapsedMs)
                .putLong(KEY_EXPIRES_ELAPSED, expiresAt ?: -1L)
                .putInt(KEY_BOOT_COUNT, safeBootCount(it))
                .apply()
            postOngoingNotification(it, state)
            com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.notifyPolicyChanged()
        }
        return state
    }

    @Synchronized
    fun endAdultSession(context: Context? = null): String? {
        val ended = activeAdultSession
        val prevTarget = ended?.targetKey
        if (ended != null && context != null) {
            val now = safeElapsedRealtime()
            // A late look does not make the visit longer: it was over when its time ran out or the app was left.
            val endedAt = listOfNotNull(now, ended.expiresAtElapsedMs, adultLeftSinceElapsedMs).min()
            ParentAuditTracker.onAppOnlyEnded(
                context, ended.targetKey, TrustedTimeClock.now(context = context).trustedUtcMs - (now - endedAt),
                (endedAt - ended.startedAtElapsedMs).coerceAtLeast(0L)
            )
        }
        activeAdultSession = null
        adultLeftSinceElapsedMs = null
        activeChildSessions.clear()
        childLeftSinceElapsedMs.clear()
        context?.let {
            clearSessionKeys(it)
            cancelOngoingNotification(it)
            if (prevTarget != null) com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.notifyPolicyChanged()
        }
        return prevTarget
    }

    @Synchronized
    fun onForegroundChanged(
        context: Context?,
        visiblePackages: Set<String>,
        selfPackage: String = "com.omnimonitor.app",
        nowElapsedMs: Long = safeElapsedRealtime(),
        activeWebTarget: String? = null
    ): Boolean {
        if (visiblePackages.isEmpty()) return false
        val nonTransient = visiblePackages.filterNot { isTransientSystemOrIme(it, selfPackage) }
        if (nonTransient.isEmpty()) return false

        var adultEnded = false
        val adult = getActiveAdultSession(context, nowElapsedMs)
        if (adult != null && adult.duration == AdultSessionDuration.UNTIL_CLOSE) {
            if (isTargetVisible(adult.targetKey, visiblePackages, activeWebTarget)) {
                adultLeftSinceElapsedMs = null
            } else {
                val leftAt = adultLeftSinceElapsedMs ?: nowElapsedMs.also { adultLeftSinceElapsedMs = it }
                if (nowElapsedMs - leftAt >= BRIEF_SWITCH_GRACE_MS) {
                    endAdultSession(context)
                    adultEnded = true
                }
            }
        }

        val childIt = activeChildSessions.iterator()
        while (childIt.hasNext()) {
            val childTarget = childIt.next()
            val intentionExp = childIntentionExpiresByTarget[childTarget]
            if (intentionExp != null && nowElapsedMs >= intentionExp) {
                childIt.remove()
                childIntentionExpiresByTarget.remove(childTarget)
                childLeftSinceElapsedMs.remove(childTarget)
                continue
            }
            if (isTargetVisible(childTarget, visiblePackages, activeWebTarget)) {
                childLeftSinceElapsedMs.remove(childTarget)
            } else {
                val leftAt = childLeftSinceElapsedMs.getOrPut(childTarget) { nowElapsedMs }
                if (nowElapsedMs - leftAt >= BRIEF_SWITCH_GRACE_MS) {
                    childIt.remove()
                    childLeftSinceElapsedMs.remove(childTarget)
                }
            }
        }
        return adultEnded
    }

    @Synchronized
    fun onScreenOff(context: Context? = null): Boolean {
        activeChildSessions.clear()
        childLeftSinceElapsedMs.clear()
        childIntentionExpiresByTarget.clear()
        val hadAdult = getActiveAdultSession(context) != null
        if (hadAdult) {
            endAdultSession(context)
            return true
        }
        return false
    }

    private fun isTargetVisible(
        targetKey: String,
        visiblePackages: Set<String>,
        activeWebTarget: String?
    ): Boolean {
        if (targetKey.startsWith("webgame:")) {
            val browserVisible = visiblePackages.any(UrlBarGamingWatcher::isBrowser)
            if (!browserVisible) return false
            val watcherTarget = activeWebTarget ?: UrlBarGamingWatcher.lastMatch.value?.let {
                "webgame:${it.matchedDomain}"
            }
            return targetKey in visiblePackages ||
                (watcherTarget != null && isSharedTarget(watcherTarget))
        }
        return targetKey in visiblePackages
    }

    internal fun isTransientSystemOrIme(pkg: String, selfPackage: String): Boolean {
        return pkg == selfPackage ||
            pkg == "com.omniguard.app" ||
            pkg == "com.omniguard.shared" ||
            pkg == "com.omnimonitor.app" ||
            pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true) ||
            pkg.contains("honeyboard", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true)
    }

    @Synchronized
    fun evaluateSharedTarget(
        sharedModeActive: Boolean,
        targetKey: String,
        remainingBudgetMs: Long,
        isScheduledLock: Boolean,
        nowElapsedMs: Long = safeElapsedRealtime(),
        context: Context? = null
    ): SharedGateDecision {
        val canonicalKey = canonicalTargetKey(targetKey)
        if (!sharedModeActive || !isSharedTarget(canonicalKey)) {
            return SharedGateDecision.NOT_SHARED
        }
        val adult = getActiveAdultSession(context, nowElapsedMs)
        if (adult != null && canonicalTargetKey(adult.targetKey) == canonicalKey) {
            return SharedGateDecision.ALLOW_ADULT_UNCOUNTED
        }
        if (isScheduledLock || remainingBudgetMs <= 0L) {
            activeChildSessions.remove(canonicalKey)
            return SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO
        }
        if (canonicalKey in activeChildSessions) {
            return SharedGateDecision.ALLOW_CHILD_COUNTED
        }
        return SharedGateDecision.SHOW_CHOOSER
    }

    private fun restoreFromPrefs(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val target = prefs.getString(KEY_TARGET, null) ?: return
        val durName = prefs.getString(KEY_DURATION, null) ?: return
        val duration = AdultSessionDuration.entries.firstOrNull { it.name == durName } ?: return
        val savedBootCount = prefs.getInt(KEY_BOOT_COUNT, -1)
        if (savedBootCount != safeBootCount(context)) {
            clearSessionKeys(context)
            return
        }
        val started = prefs.getLong(KEY_STARTED_ELAPSED, 0L)
        val expiresRaw = prefs.getLong(KEY_EXPIRES_ELAPSED, -1L)
        val expires = if (expiresRaw > 0L) expiresRaw else null
        val nowElapsed = safeElapsedRealtime()
        if (started > nowElapsed || (expires != null && nowElapsed >= expires)) {
            if (expires != null && started <= nowElapsed) {
                ParentAuditTracker.onAppOnlyEnded(
                    context, target, TrustedTimeClock.now(context = context).trustedUtcMs - (nowElapsed - expires), expires - started
                )
            }
            clearSessionKeys(context)
            return
        }
        activeAdultSession = AdultSessionState(target, duration, started, expires)
    }

    /** The last session of this process, also when it is over by now. */
    private var lastSavedTime: SavedParentTime? = null

    /** For [UsageCatchUp]: whose time the last minutes were, as it is saved. */
    @Synchronized
    internal fun savedParentTime(context: Context): SavedParentTime? = readSavedTime(context) ?: lastSavedTime

    private fun readSavedTime(context: Context): SavedParentTime? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SavedParentTime(
            target = prefs.getString(KEY_TARGET, null) ?: return null,
            startElapsedMs = prefs.getLong(KEY_STARTED_ELAPSED, 0L),
            endElapsedMs = prefs.getLong(KEY_EXPIRES_ELAPSED, -1L).takeIf { it > 0L },
            bootCount = prefs.getInt(KEY_BOOT_COUNT, -1)
        )
    }

    /** Leaves the Shared Phone Mode switch, which lives in the same file, as it is. */
    private fun clearSessionKeys(context: Context) {
        readSavedTime(context)?.let { lastSavedTime = it.endedNow(context, safeElapsedRealtime()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TARGET)
            .remove(KEY_DURATION)
            .remove(KEY_STARTED_ELAPSED)
            .remove(KEY_EXPIRES_ELAPSED)
            .remove(KEY_BOOT_COUNT)
            .apply()
    }

    internal fun safeBootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0)

    private fun postOngoingNotification(context: Context, state: AdultSessionState) {
        runCatching {
            OmniAlerts.ensureChannels(context)
            val endIntent = Intent(context, GuardMonitorService::class.java).apply {
                action = GuardMonitorService.ACTION_END_ADULT_SESSION
            }
            val endPending = PendingIntent.getService(
                context,
                ADULT_SESSION_NOTIF_ID,
                endIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val notif = NotificationCompat.Builder(context, NotificationTier.P3_QUIET_DIGEST.channelId)
                .setSmallIcon(R.drawable.ic_stat_app)
                .setContentTitle("${GameLockoutCoordinator.getHumanAppLabel(context, state.targetKey)} is open for you (${state.duration.label})")
                .setContentText("Its time is not counted. All other limits stay on.")
                .setOngoing(true)
                .setSilent(true)
                .addAction(0, "End Now", endPending)
                .build()
            nm.notify(ADULT_SESSION_NOTIF_ID, notif)
        }
    }

    private fun cancelOngoingNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(ADULT_SESSION_NOTIF_ID)
        }
    }

    private fun safeElapsedRealtime(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
}

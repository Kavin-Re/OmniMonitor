package com.omnimonitor.app.feature.lockout

import com.omniguard.app.R
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.usage.UsageEventStream
import com.omnimonitor.app.core.usage.UsageTransition
import com.omnimonitor.app.core.usage.VisibleAppsState
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.omniguard.app.GuardMainActivity
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.telemetry.notifications.NotificationSnoozeRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

data class DiscoveredGameApp(
    val packageName: String,
    val label: String,
    val classification: GameClassification,
    val includedInPool: Boolean,
    val isProtected: Boolean
)

data class LiveLockoutBanner(
    val ruleId: String,
    val packageName: String,
    val action: EnforcementAction,
    val remainingBudgetMs: Long,
    val warningMinutesLeft: Int?
)

private data class LiveCountdown(val packageName: String, val remainingMs: Long, val inSaveGrace: Boolean, val endsWith: String)

object GameLockoutCoordinator {
    const val DEFAULT_GAMES_POOL_ID = "games_pool_default"

    private val _liveBanner = MutableStateFlow<LiveLockoutBanner?>(null)
    val liveBanner: StateFlow<LiveLockoutBanner?> = _liveBanner.asStateFlow()

    @Volatile
    var drillModeEnabled: Boolean = false

    @Volatile
    var mindfulPauseEnabled: Boolean = false

    @Volatile
    var currentlyLockedPackages: Set<String> = emptySet()

    /** The rule that locks each package in [currentlyLockedPackages], so a pass is granted for the right rule. */
    @Volatile
    var lockedRuleByPackage: Map<String, String> = emptyMap()
        private set

    private var callYieldLoggedFor: String? = null

    @Volatile
    private var lastTickElapsedMs: Long = 0L
    private var lastTickUptimeMs: Long = 0L
    private var lastTickCounted = true

    @Volatile
    private var screenOffAtElapsedMs: Long = 0L

    private val idleLoggedPackages: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The phone may sleep before the next tick, so the end of use is remembered here. */
    fun onScreenOff(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        screenOffAtElapsedMs = nowElapsedMs
        idleLoggedPackages.clear()
        IdlePauseDetector.reset()
    }

    /**
     * How much of the time since the last tick was use. [lastCounted]: the screen was on and unlocked at that tick.
     * Sleep never counts, and nothing counts between the screen going off and the first look after it.
     */
    internal fun usedSinceLastTick(
        elapsedMs: Long, awakeMs: Long, lastCounted: Boolean, screenOffAfterMs: Long?, limitedAppWasVisible: Boolean
    ): Long {
        val used = when {
            screenOffAfterMs != null -> screenOffAfterMs
            !lastCounted -> elapsedMs.coerceAtMost(FAST_TICK_MS)
            else -> elapsedMs
        }
        return used.coerceAtMost(awakeMs).coerceIn(0L, 60_000L)
            // Nothing limited was open at the last tick, so an app open now was opened just before this one.
            .let { if (limitedAppWasVisible) it else it.coerceAtMost(FAST_TICK_MS) }
    }

    private val sentWarnings = mutableSetOf<String>()
    private var foregroundCursor = ForegroundEventCursor()

    /** Whether the last tick saw something with a limit. If not, the next tick may wait longer. */
    @Volatile
    private var limitedAppVisible = true

    fun isLimitedAppOpen(): Boolean = limitedAppVisible

    const val FAST_TICK_MS = 1_500L
    const val SLOW_TICK_MS = 15_000L

    /** In Parent Mode only its end matters. This is how late the 2 minutes on the home screen may be noticed. */
    const val PARENT_MODE_TICK_MS = 10_000L

    /** [wokenByWindows]: the accessibility service is on and starts a tick whenever another app opens. */
    fun nextTickDelayMs(
        context: Context,
        wokenByWindows: Boolean,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Long {
        if (!wokenByWindows) return FAST_TICK_MS
        ParentModeManager.remainingMs(context, nowElapsedMs)?.let { return it.coerceIn(1L, PARENT_MODE_TICK_MS) }
        return when {
            limitedAppVisible -> FAST_TICK_MS
            SharedAppSessionManager.getActiveAdultSession(context, nowElapsedMs) != null -> FAST_TICK_MS
            else -> SLOW_TICK_MS
        }
    }

    private val tickMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var lastObservedForegroundPkg: String? = null

    /** The app opened last, not counting our own screens, so leaving the mindful pause is not a new opening. */
    private var openedPkg: String? = null
    private var enrollmentCheckedFor: String? = null
    private var webAppHosts: WebAppHosts? = null

    /** Null until the limits were read once. */
    private var limitedWebApps: Set<String>? = null

    /** Apps that count as shown although Android only reports them as paused, such as a floating video. */
    private var shownWhilePaused: Set<String> = emptySet()

    @Volatile
    var sleepSchedule: LockScheduleWindow = LockScheduleWindow(
        id = "sleep",
        name = "Night Quiet (23:00–07:00)",
        startMinuteOfDay = 23 * 60,
        endMinuteOfDay = 7 * 60,
        zoneId = ZoneId.systemDefault().id,
        enabled = false
    )

    @Volatile
    var studySchedule: LockScheduleWindow = LockScheduleWindow(
        id = "study",
        name = "Study (09:00–12:00)",
        startMinuteOfDay = 9 * 60,
        endMinuteOfDay = 12 * 60,
        zoneId = ZoneId.systemDefault().id,
        enabled = false
    )

    fun formatMinuteOfDay(min: Int): String {
        val m = ((min % 1440) + 1440) % 1440
        return "%02d:%02d".format(m / 60, m % 60)
    }

    fun loadPersistedState(context: Context) {
        val prefs = context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE)
        val startMin = prefs.getInt("sleep_start_min", 23 * 60)
        val endMin = prefs.getInt("sleep_end_min", 7 * 60)
        sleepSchedule = sleepSchedule.copy(
            startMinuteOfDay = startMin,
            endMinuteOfDay = endMin,
            name = "Night Quiet (${formatMinuteOfDay(startMin)}–${formatMinuteOfDay(endMin)})",
            zoneId = GuardZone.id(context),
            enabled = prefs.getBoolean("sleep_enabled", false)
        )
        studySchedule = studySchedule.copy(zoneId = GuardZone.id(context), enabled = prefs.getBoolean("study_enabled", false))
        mindfulPauseEnabled = prefs.getBoolean("mindful_pause_enabled", false)
    }

    fun setSleepWindow(context: Context, startMinuteOfDay: Int, endMinuteOfDay: Int) {
        val s = startMinuteOfDay.coerceIn(0, 1439)
        val e = endMinuteOfDay.coerceIn(0, 1439)
        sleepSchedule = sleepSchedule.copy(
            startMinuteOfDay = s,
            endMinuteOfDay = e,
            name = "Night Quiet (${formatMinuteOfDay(s)}–${formatMinuteOfDay(e)})"
        )
        context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE).edit()
            .putInt("sleep_start_min", s)
            .putInt("sleep_end_min", e)
            .apply()
    }

    fun setMindfulPauseEnabled(context: Context, enabled: Boolean) {
        mindfulPauseEnabled = enabled
        context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE)
            .edit().putBoolean("mindful_pause_enabled", enabled).apply()
    }

    fun setScheduleEnabled(context: Context, scheduleId: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE)
        if (scheduleId == "sleep") {
            sleepSchedule = sleepSchedule.copy(enabled = enabled)
            prefs.edit().putBoolean("sleep_enabled", enabled).apply()
        } else if (scheduleId == "study") {
            studySchedule = studySchedule.copy(enabled = enabled)
            prefs.edit().putBoolean("study_enabled", enabled).apply()
        }
    }

    suspend fun activateChildProtectionDefaults(context: Context, includeYoutube: Boolean = true) {
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = ensureDefaultGamesPool(context)
        if (!rule.enabled) {
            dao.upsertRule(rule.copy(enabled = true, updatedAtUtc = TrustedTimeClock.now().trustedUtcMs))
        }
        syncInstalledGamesToPool(context, rule.ruleId)
        if (includeYoutube) {
            val ytInstalled = runCatching {
                context.packageManager.getPackageInfo("com.google.android.youtube", 0)
                true
            }.getOrDefault(false)
            if (ytInstalled) {
                setAppPoolMembership(context, rule.ruleId, "com.google.android.youtube", included = true)
            }
        }
        setScheduleEnabled(context, "sleep", true)
        startEnforcementService(context)
    }

    /** The one name Android gives to every app opened with "Try now" when it reports usage. It was never installed. */
    internal const val INSTANT_APP = "android.instant_app"
    private const val INSTANT_APPS_SUPERVISOR = "com.google.android.instantapps.supervisor"

    private const val RESTING_REASON = "This app is taking a break."
    private const val PREF_SYNC = "omnimonitor_lock_sync"
    private const val KEY_COUNT_ONLY_PACKAGES = "count_only_packages"
    private const val KEY_GRANT_EPOCH = "grant_epoch"
    private const val KEY_SENT_WARNINGS = "sent_warnings_persisted"
    private const val LIVE_TIMER_NOTIF_ID = 4209
    private const val TIME_CUE_NOTIF_ID = 4200
    private const val TIME_LEFT_TODAY = "Time left today"

    private val countOnlyWindowStartByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val countOnlyAccMsByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val countOnlyLastSeenByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isCountOnlyYoutubeEnabled(context: Context): Boolean {
        val set = context.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
            .getStringSet(KEY_COUNT_ONLY_PACKAGES, emptySet()) ?: emptySet()
        return "com.google.android.youtube" in set || SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY in set
    }

    fun setCountOnlyYoutubeEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
        val current = (prefs.getStringSet(KEY_COUNT_ONLY_PACKAGES, emptySet()) ?: emptySet()).toMutableSet()
        if (enabled) {
            current.add("com.google.android.youtube")
            current.add(SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY)
        } else {
            current.remove("com.google.android.youtube")
            current.remove(SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY)
        }
        prefs.edit().putStringSet(KEY_COUNT_ONLY_PACKAGES, current).apply()
    }

    fun isCountOnlyTarget(context: Context, packageName: String): Boolean {
        val prefs = context.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
        val set = prefs.getStringSet(KEY_COUNT_ONLY_PACKAGES, emptySet()) ?: emptySet()
        val canonical = SharedAppSessionManager.canonicalTargetKey(packageName)
        return packageName in set || canonical in set
    }

    fun getGrantEpoch(context: Context): Int =
        context.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE).getInt(KEY_GRANT_EPOCH, 0)

    fun incrementGrantEpoch(context: Context) {
        val prefs = context.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_GRANT_EPOCH, prefs.getInt(KEY_GRANT_EPOCH, 0) + 1).apply()
    }

    suspend fun startStudySprint(context: Context, durationMinutes: Int): Int {
        val safeMin = durationMinutes.coerceIn(5, 180)
        val dao = AppDatabase.getInstance(context).lockDao()
        val nowUtc = TrustedTimeClock.now().trustedUtcMs
        val nowEl = SystemClock.elapsedRealtime()
        val durationMs = safeMin * 60_000L
        dao.upsertTimer(
            LockTimerEntity(
                timerKey = "study_sprint:$DEFAULT_GAMES_POOL_ID",
                ruleId = DEFAULT_GAMES_POOL_ID,
                packageName = "*",
                userSerial = ReinstallGuard.currentUserSerial(context),
                timerType = "STUDY_SPRINT",
                startedAtUtc = nowUtc,
                expiresAtUtc = nowUtc + durationMs,
                lastActiveElapsedMs = nowEl,
                bootId = "runtime",
                active = true
            )
        )
        return safeMin
    }

    suspend fun stopStudySprint(context: Context) {
        val dao = AppDatabase.getInstance(context).lockDao()
        dao.deactivateTimer("study_sprint:$DEFAULT_GAMES_POOL_ID")
    }

    /**
     * True when a call is on screen or ringing and must not be covered. An open microphone alone is not enough:
     * in-game voice chat and a call left running behind a game also use MODE_IN_COMMUNICATION.
     */
    fun isCallActive(context: Context, foregroundPkg: String?): Boolean {
        val callState = runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            @Suppress("DEPRECATION")
            tm?.callState ?: android.telephony.TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(android.telephony.TelephonyManager.CALL_STATE_IDLE)
        val audioMode = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.mode ?: android.media.AudioManager.MODE_NORMAL
        }.getOrDefault(android.media.AudioManager.MODE_NORMAL)
        val dialer = runCatching {
            context.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()
        return com.omniguard.app.GuardNotificationListenerService.incomingCalls.isRinging() ||
            ProtectedPackageGuard.shouldYieldForCall(callState, audioMode, foregroundPkg, dialer)
    }

    fun isCallRinging(context: Context): Boolean {
        val callState = runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            @Suppress("DEPRECATION")
            tm?.callState ?: android.telephony.TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(android.telephony.TelephonyManager.CALL_STATE_IDLE)
        val audioMode = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.mode ?: android.media.AudioManager.MODE_NORMAL
        }.getOrDefault(android.media.AudioManager.MODE_NORMAL)
        return ProtectedPackageGuard.isCallRinging(callState, audioMode) ||
            com.omniguard.app.GuardNotificationListenerService.incomingCalls.isRinging()
    }

    fun getHumanAppLabel(context: Context?, packageName: String): String {
        val canonical = SharedAppSessionManager.canonicalTargetKey(packageName)
        if (canonical == SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY) return "YouTube (Browser)"
        if (packageName.startsWith("webgame:")) return packageName.removePrefix("webgame:")
        if (packageName == INSTANT_APP) return "Instant app"
        if (context == null) return packageName
        return runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
    }

    @Volatile private var lastTimerLabel: String? = null
    @Volatile private var lastTimerInGrace: Boolean = false
    @Volatile private var lastTimerEndMs: Long = 0L
    @Volatile private var lastWidgetState: String? = null

    fun cancelLiveCountdownNotification(context: Context?) {
        lastTimerLabel = null
        lastTimerInGrace = false
        lastTimerEndMs = 0L
        if (context == null) return
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(LIVE_TIMER_NOTIF_ID)
        }
    }

    fun updateLiveCountdownNotification(
        context: Context?,
        nm: NotificationManager?,
        appLabel: String,
        remainingMs: Long,
        inSaveGrace: Boolean,
        isTwoPhone: Boolean,
        endsWith: String = TIME_LEFT_TODAY
    ) {
        if (context == null || nm == null || remainingMs <= 0L) {
            cancelLiveCountdownNotification(context)
            return
        }
        val expectedEndMs = System.currentTimeMillis() + remainingMs
        val shownLabel = "$appLabel|$endsWith"
        if (shownLabel == lastTimerLabel &&
            inSaveGrace == lastTimerInGrace &&
            kotlin.math.abs(expectedEndMs - lastTimerEndMs) < 5_000L
        ) {
            return
        }
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canNotify) return
        val channel = GuardChannels.LIVE_TIMER.ensure(context)
        val publicNotif = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle("Play timer")
            .setSilent(true)
            .build()

        val title = if (inSaveGrace) "Time to save and finish" else appLabel
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle(title)
            .setContentText(if (inSaveGrace) "Today's time is used up" else endsWith)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setWhen(expectedEndMs)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotif)

        val homeIntent = PendingIntent.getActivity(
            context,
            LIVE_TIMER_NOTIF_ID + 1,
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, if (inSaveGrace) "Close App Now" else "Take a Break", homeIntent)
        if (isTwoPhone && !inSaveGrace) {
            val askIntent = PendingIntent.getActivity(
                context,
                LIVE_TIMER_NOTIF_ID + 2,
                Intent(context, GuardMainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("navigate_to", "lockout")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Ask for Time", askIntent)
        }
        runCatching { nm.notify(LIVE_TIMER_NOTIF_ID, builder.build()) }.onSuccess {
            lastTimerLabel = shownLabel
            lastTimerInGrace = inSaveGrace
            lastTimerEndMs = expectedEndMs
        }
    }

    /**
     * Activates Shared Phone Mode (1 device used together where calls/messages/banking/work stay open,
     * while Games, YouTube & Spotify stay locked behind Quick PIN & Night Quiet).
     */
    suspend fun activateSharedDeviceDefaults(
        context: Context,
        includeSpotify: Boolean = true,
        includeYoutube: Boolean = true
    ) {
        activateChildProtectionDefaults(context, includeYoutube = includeYoutube)
        if (!includeYoutube) {
            setAppPoolMembership(context, DEFAULT_GAMES_POOL_ID, "com.google.android.youtube", included = false)
        }
        val spotifyInstalled = runCatching {
            context.packageManager.getPackageInfo("com.spotify.music", 0)
            true
        }.getOrDefault(false)
        if (spotifyInstalled || !includeSpotify) {
            setAppPoolMembership(context, DEFAULT_GAMES_POOL_ID, "com.spotify.music", included = includeSpotify)
        }
        SharedAppSessionManager.setSharedModeEnabled(context, true)
    }

    fun startEnforcementService(context: Context) {
        val intent = Intent(context, com.omniguard.app.GuardMonitorService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    suspend fun createCustomRule(context: Context, name: String, dailyBudgetMinutes: Int): LockRuleEntity {
        val dao = AppDatabase.getInstance(context).lockDao()
        val id = "custom_${System.currentTimeMillis()}"
        val rule = LockRuleEntity(
            ruleId = id,
            name = name.trim().ifBlank { "Custom Rule" },
            isPoolRule = true,
            dailyBudgetMs = dailyBudgetMinutes.coerceAtLeast(0) * 60_000L,
            maxSessionMs = 0L,
            cooldownMinutes = 0,
            gapForgivenessMs = 240_000L,
            zoneId = GuardZone.id(context),
            resetHour = 4,
            rolloverEnabled = false,
            enabled = true,
            strictMode = false,
            updatedAtUtc = TrustedTimeClock.now().trustedUtcMs
        )
        dao.upsertRule(rule)
        return rule
    }

    suspend fun ensureDefaultGamesPool(context: Context): LockRuleEntity {
        loadPersistedState(context)
        val dao = AppDatabase.getInstance(context).lockDao()
        val existing = dao.getRule(DEFAULT_GAMES_POOL_ID)
        if (existing != null) return existing

        val defaultRule = LockRuleEntity(
            ruleId = DEFAULT_GAMES_POOL_ID,
            name = "All Games Pool",
            isPoolRule = true,
            dailyBudgetMs = 60L * 60_000L, // 60 min default
            maxSessionMs = 30L * 60_000L,  // 30 min max continuous session
            cooldownMinutes = 15,
            gapForgivenessMs = 240_000L,   // 4 min gap forgiveness
            zoneId = GuardZone.id(context),
            resetHour = 4,
            rolloverEnabled = false,
            enabled = false, // user explicitly enables when ready
            strictMode = false,
            updatedAtUtc = TrustedTimeClock.now().trustedUtcMs
        )
        dao.upsertRule(defaultRule)
        syncInstalledGamesToPool(context, DEFAULT_GAMES_POOL_ID)
        return defaultRule
    }

    /** Looks only at the apps in [only], or at all when it is null. */
    suspend fun discoverInstalledGames(
        context: Context, ruleId: String = DEFAULT_GAMES_POOL_ID, only: Collection<String>? = null
    ): List<DiscoveredGameApp> {
        val dao = AppDatabase.getInstance(context).lockDao()
        val pm = context.packageManager
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val existingMembers = dao.getMembersForRule(ruleId).associateBy { it.packageName }
        val dynamicProtected by lazy { ProtectedPackageGuard.collectDynamicProtectedPackages(context) }

        val apps = only?.mapNotNull { runCatching { pm.getApplicationInfo(it, 0) }.getOrNull() }
            ?: runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
        return apps.mapNotNull { info ->
            val pkg = info.packageName
            if (ProtectedPackageGuard.isUntouchedEssential(pkg, isGame = info.category == ApplicationInfo.CATEGORY_GAME)) {
                return@mapNotNull null
            }
            val member = existingMembers[pkg]
            val override = when {
                member == null -> null
                member.excluded -> "EXCLUDE"
                else -> "INCLUDE"
            }
            val candidate = GameCandidateInfo(
                packageName = pkg,
                category = info.category,
                manualOverride = override,
                pwaConfirmedByUser = member != null && !member.excluded
            )
            val cls = GameClassifier.classify(candidate)
            if (cls == GameClassification.NON_GAME || cls == GameClassification.NEVER_AUTO_LOCK ||
                ProtectedPackageGuard.isProtectedStatic(pkg, dynamicProtected, context.packageName).isProtected
            ) {
                return@mapNotNull null
            }
            val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(pkg)
            DiscoveredGameApp(
                packageName = pkg,
                label = label,
                classification = cls,
                includedInPool = GameClassifier.isIncludedInPool(candidate),
                isProtected = false
            )
        }.sortedBy { it.label.lowercase() }
    }

    suspend fun syncInstalledGamesToPool(context: Context, ruleId: String = DEFAULT_GAMES_POOL_ID): Int {
        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val discovered = discoverInstalledGames(context, ruleId)
        var synced = 0
        for (app in discovered) {
            if (app.includedInPool) {
                val signer = ReinstallGuard.getSignerSha256(context, app.packageName)
                dao.upsertMember(
                    LockRuleMemberEntity(
                        ruleId = ruleId,
                        packageName = app.packageName,
                        userSerial = userSerial,
                        signerSha256 = signer,
                        source = app.classification.name,
                        excluded = false
                    )
                )
                synced++
            }
        }
        return synced
    }

    suspend fun setAppPoolMembership(
        context: Context,
        ruleId: String,
        packageName: String,
        included: Boolean
    ) {
        if (ProtectedPackageGuard.checkPackage(context, packageName).isProtected) return
        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val signer = ReinstallGuard.getSignerSha256(context, packageName)
        dao.upsertMember(
            LockRuleMemberEntity(
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                signerSha256 = signer,
                source = if (included) "MANUAL_INCLUDE" else "MANUAL_EXCLUDE",
                excluded = !included
            )
        )
    }

    /**
     * Evaluates active lockout rules against current foreground/visible package,
     * interactive/keyguard state, and DND filter; updates ('*', -1) union pool usage
     * and enforces T1/T2 locks when budget or session limits are reached.
     */
    suspend fun tickEnforcement(context: Context) {
        tickMutex.withLock {
            val gap = runCatching { ProtectionHeartbeat.beat(context) }.getOrNull()
            tickEnforcementLocked(context)
            if (gap != null) {
                runCatching {
                    if (AppDatabase.getInstance(context).lockDao().getEnabledRules().isNotEmpty()) {
                        ProtectionHeartbeat.report(context, gap)
                    }
                }
            }
        }
    }

    /** Runs [block] while no tick can suspend an app again. */
    internal suspend fun <T> withoutEnforcement(block: () -> T): T = tickMutex.withLock { block() }

    private suspend fun expireRuleTimers(
        dao: LockDao,
        activeTimers: List<com.omnimonitor.app.core.database.entity.LockTimerEntity>,
        nowUtc: Long,
        nowElapsed: Long
    ): List<com.omnimonitor.app.core.database.entity.LockTimerEntity> {
        val expiredTimers = activeTimers.filter { t ->
            val wallExpired = t.expiresAtUtc <= nowUtc
            val elapsedExpired = t.lastActiveElapsedMs > 0L && nowElapsed >= t.lastActiveElapsedMs &&
                (t.timerType == "PASS" || t.timerType == "BREAK_GLASS" || t.timerType == "APP_PASS")
            wallExpired || elapsedExpired
        }
        expiredTimers.forEach { dao.deactivateTimer(it.timerKey) }
        val expiredKeys = expiredTimers.map { it.timerKey }.toSet()
        return activeTimers.filter { it.timerKey !in expiredKeys }
    }

    private fun isPackageCoveredByAppPass(pkg: String, appPassTargets: Set<String>): Boolean =
        appPassTargets.any { appPassKey(it) == appPassKey(pkg) }

    /** One pass for YouTube is for its app and its website. Adult sessions still tell them apart. */
    internal fun appPassKey(target: String): String =
        if (target == YOUTUBE_APP) SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY
        else SharedAppSessionManager.canonicalTargetKey(target)

    private const val YOUTUBE_APP = "com.google.android.youtube"

    /** What a pass for [target] is called. "YouTube (Browser)" would name only half of it. */
    internal fun appPassLabel(context: Context, target: String): String =
        if (appPassKey(target) == SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY) "YouTube" else getHumanAppLabel(context, target)

    /** Until when the web filter lets YouTube's website through, in elapsed time. 0 when it does not. */
    @Volatile
    private var youtubePassUntilElapsedMs = 0L

    internal fun isYoutubePassOpen(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean = nowElapsedMs < youtubePassUntilElapsedMs

    private fun publishYoutubePass(untilElapsedMs: Long) {
        val changed = (youtubePassUntilElapsedMs > 0L) != (untilElapsedMs > 0L)
        youtubePassUntilElapsedMs = untilElapsedMs
        // Names that were answered before are remembered by the filter, so it starts again.
        if (changed) com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService.notifyPolicyChanged()
    }

    /** What keeps [target] closed even with a pass for it: a parent's pause or a study sprint of any of its limits. */
    internal suspend fun whatOutranksAppPass(context: Context, target: String, ruleId: String, nowUtc: Long): String? {
        val dao = AppDatabase.getInstance(context).lockDao()
        val timers = dao.getActiveTimers().filter { it.timerType == "STUDY_SPRINT" && it.expiresAtUtc > nowUtc }
        for (rule in dao.getEnabledRules()) {
            val limitsTarget = rule.ruleId == ruleId || dao.getMembersForRule(rule.ruleId)
                .any { !it.excluded && appPassKey(it.packageName) == appPassKey(target) }
            if (!limitsTarget) continue
            if (GrantsLedger.allowance(context, rule, nowUtc).lockNow) return "Paused by a parent"
            if (timers.any { it.ruleId == rule.ruleId }) return "Study time"
        }
        return null
    }

    private suspend fun evaluateActivePassCountdown(
        context: Context,
        dao: LockDao,
        nm: NotificationManager?,
        rule: LockRuleEntity,
        cycleKey: String,
        members: Set<String>,
        onScreen: Set<String>,
        validTimers: List<com.omnimonitor.app.core.database.entity.LockTimerEntity>,
        allowance: RuleAllowance,
        currentUsage: com.omnimonitor.app.core.database.entity.LockPoolUsageEntity?,
        isScheduledLock: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        adultSessionTarget: String?,
        foregroundPkg: String?,
        interruptionFilter: Int,
        nowUtc: Long,
        nowElapsed: Long,
        currentCountdown: LiveCountdown?
    ): LiveCountdown? {
        val inUse = onScreen.firstOrNull { it in members && !isCountOnlyTarget(context, it) }
        val pass = validTimers.filter { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" }.maxBy { it.expiresAtUtc }
        val left = pass.expiresAtUtc - nowUtc
        val closesAfter = isScheduledLock || allowance.remainingMs(currentUsage?.usedMs ?: 0L) <= 0L
        if (inUse != null && closesAfter && isInteractive && !isKeyguardLocked && adultSessionTarget == null &&
            !isCallActive(context, foregroundPkg)
        ) {
            if (left <= 5 * 60_000L) {
                dispatchWarningOnce(
                    context, dao, nm, rule.ruleId, cycleKey, inUse, if (left <= 60_000L) 1 else 5,
                    suppressedByDnd = SessionEnforcementEngine.isDndActive(interruptionFilter),
                    nowUtc = nowUtc, nowElapsed = nowElapsed,
                    kind = TimeCue.EXTRA_TIME, period = pass.expiresAtUtc.toString(), remainingMs = left
                )
            }
            if (left < (currentCountdown?.remainingMs ?: Long.MAX_VALUE)) {
                return LiveCountdown(inUse, left, inSaveGrace = false, endsWith = "Extra time left")
            }
        }
        return currentCountdown
    }

    private fun handleRingingOrIdleOverlay(
        context: Context,
        callActive: Boolean,
        callRinging: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        isSplitScreen: Boolean,
        hasLiveAccessibility: Boolean,
        foregroundPkg: String?,
        activeWebGameTag: String?,
        urlMatchBrowserPkg: String?,
        policyInputs: List<RuleLockInput>,
        enforcedThisTick: Map<String, String>,
        activeNonExcludedLimitedPkg: String?,
        nowUtc: Long,
        nowElapsed: Long
    ) {
        IdlePauseDetector.setForegroundGame(
            context = context,
            activePackage = if (isInteractive && !isKeyguardLocked && !callActive) activeNonExcludedLimitedPkg else null,
            nowElapsedMs = nowElapsed
        )
        val defaultDialer = runCatching {
            context.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()
        val playedWhileRinging = setOfNotNull(foregroundPkg, activeWebGameTag?.takeIf { foregroundPkg == urlMatchBrowserPkg })
            .firstOrNull { pkg -> policyInputs.any { pkg in it.members && pkg !in it.exemptMembers } }
        val ringingOverGame = callRinging &&
            isInteractive &&
            !isKeyguardLocked &&
            !isSplitScreen &&
            playedWhileRinging != null &&
            foregroundPkg != context.packageName &&
            !ProtectedPackageGuard.isCallApp(foregroundPkg, defaultDialer)
        if (ringingOverGame && playedWhileRinging != null) {
            val now = queryVisiblePackages(context, nowUtc).first
            if (isCallRinging(context) && !ProtectedPackageGuard.isCallApp(now, defaultDialer)) {
                BlockerLauncher.launchOptional(context, LockedAppActivity.callPauseIntent(context, playedWhileRinging))
            }
        } else if (!callActive &&
            !callRinging &&
            isInteractive &&
            !isKeyguardLocked &&
            enforcedThisTick.isEmpty() &&
            activeNonExcludedLimitedPkg != null &&
            !isSplitScreen &&
            !IdlePauseDetector.isPhoneLeftIdle(context, activeNonExcludedLimitedPkg) &&
            IdlePauseDetector.isIdlePromptDue(context, nowElapsed, activeNonExcludedLimitedPkg, hasLiveAccessibility)
        ) {
            BlockerLauncher.launchOptional(context, LockedAppActivity.idleCheckIntent(context, activeNonExcludedLimitedPkg))
        }
    }

    private suspend fun tickEnforcementLocked(context: Context) {
        loadPersistedState(context)
        val db = AppDatabase.getInstance(context)
        val dao = db.lockDao()
        runCatching { GuardZone.reconcile(context, TrustedTimeClock.now(context = context).trustedUtcMs) }
        val enabledRules = dao.getEnabledRules()
        val isInteractive = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        val isKeyguardLocked = (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked ?: false
        if (enabledRules.isEmpty()) {
            // A lock ends Parent Mode also while every limit is paused, so it is not still on when one is turned on again.
            ParentModeManager.evaluateAndTick(
                context, SystemClock.elapsedRealtime(), isInteractive, isKeyguardLocked, visiblePackages = null
            )
            ParentAuditTracker.flush(context, dao)
            _liveBanner.value = null
            publishYoutubePass(0L)
            limitedAppVisible = false
            idleLoggedPackages.clear()
            IdlePauseDetector.reset()
            refreshWidgetOnChange(context, "off")
            cancelLiveCountdownNotification(context)
            UsageAccumulator.countedUntil = CountedUntil.now(context, SystemClock.elapsedRealtime())
            saveUsage(context, dao)
            publishAndReconcile(context, dao, DesiredLockState())
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val nowUptime = SystemClock.uptimeMillis()
        var deltaMs = if (lastTickElapsedMs in 1 until nowElapsed) {
            usedSinceLastTick(
                elapsedMs = nowElapsed - lastTickElapsedMs,
                awakeMs = nowUptime - lastTickUptimeMs,
                lastCounted = lastTickCounted,
                screenOffAfterMs = (screenOffAtElapsedMs - lastTickElapsedMs).takeIf { it > 0L && lastTickCounted },
                limitedAppWasVisible = limitedAppVisible
            )
        } else 0L
        lastTickElapsedMs = nowElapsed
        lastTickUptimeMs = nowUptime

        val nowUtc = TrustedTimeClock.now(context = context, elapsedRealtimeMs = nowElapsed).trustedUtcMs
        runCatching { GuestVisitManager.isGuestVisitActive(context, dao, nowUtc, nowElapsed) }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        lastTickCounted = isInteractive && !isKeyguardLocked
        val interruptionFilter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL

        if (limitedWebApps == null) limitedWebApps = webAppsOf(enabledRules.flatMap { dao.getMembersForRule(it.ruleId) })
        val (foregroundPkg, rawMultiWindowPkgs) = queryVisiblePackages(context, nowUtc)
        if (catchUp(context, dao, enabledRules, nowUtc, nowElapsed)) deltaMs = 0L
        if (foregroundPkg != null && foregroundPkg != enrollmentCheckedFor && foregroundPkg != context.packageName) {
            enrollmentCheckedFor = foregroundPkg
            runCatching { NewAppEnroller.enroll(context, listOf(foregroundPkg)) }
        }
        val mediaPlayingShared = com.omniguard.app.GuardNotificationListenerService.activePlayingPackages
            .filter { it in SharedAppSessionManager.SHARED_APP_PACKAGES }
        val multiWindowPkgs = rawMultiWindowPkgs + mediaPlayingShared
        val urlMatch = OpenPageMemory.openPage(context, nowElapsed)
        val activeWebGameTag = if (urlMatch != null &&
            (foregroundPkg == urlMatch.browserPackage || urlMatch.browserPackage in multiWindowPkgs)
        ) {
            "webgame:${urlMatch.matchedDomain}"
        } else null

        val visiblePackages = buildSet {
            addAll(multiWindowPkgs)
            if (foregroundPkg != null) add(foregroundPkg)
            if (activeWebGameTag != null) add(activeWebGameTag)
        }
        // Music in the background is use, but nobody looks at that app, so no screen may cover the one in front.
        val onScreen = rawMultiWindowPkgs + setOfNotNull(foregroundPkg, activeWebGameTag)
        val playingInBackground = mediaPlayingShared.toSet() - onScreen
        val pauseInBackground = mutableSetOf<String>()
        if (!isInteractive || isKeyguardLocked) {
            SharedAppSessionManager.onScreenOff(context)
            GameLaunchPromptManager.onScreenOff()
            idleLoggedPackages.clear()
            IdlePauseDetector.reset()
        }
        val parentModeOn = ParentModeManager.evaluateAndTick(
                context = context,
                nowElapsedMs = nowElapsed,
                isInteractive = isInteractive,
                isKeyguardLocked = isKeyguardLocked,
                visiblePackages = onScreen
            )
        ParentAuditTracker.flush(context, dao)
        if (parentModeOn) {
            ParentAuditTracker.recordParentModeForegroundApp(context, foregroundPkg)
        }
        val callActive = isCallActive(context, foregroundPkg)
        val callRinging = isCallRinging(context)
        // Next to a call or while the phone rings, the other half of a split screen can still be played.
        val besideCall = onScreen - setOfNotNull(foregroundPkg?.takeIf { !callRinging }) - UrlBarGamingWatcher.pictureInPicturePackages - shownWhilePaused
        val isSplitScreen = onScreen.count {
            !it.startsWith("webgame:") && it !in UrlBarGamingWatcher.pictureInPicturePackages && it !in shownWhilePaused &&
                !SharedAppSessionManager.isTransientSystemOrIme(it, context.packageName)
        } > 1
        val hasLiveAccessibility = UrlBarGamingWatcher.isWorking(context)
        SharedAppSessionManager.onForegroundChanged(
            context = context,
            visiblePackages = visiblePackages,
            selfPackage = context.packageName,
            nowElapsedMs = nowElapsed,
            activeWebTarget = activeWebGameTag
        )
        GameLaunchPromptManager.onForegroundChanged(
            visiblePackages = visiblePackages,
            selfPackage = context.packageName,
            nowElapsedMs = nowElapsed
        )
        val policyInputs = mutableListOf<RuleLockInput>()
        val rulesLockedThisTick = mutableSetOf<String>()
        var burstThisTick: Boolean? = null // One opening counts once, also for an app in several rules.
        val enforcedThisTick = mutableMapOf<String, String>()
        var activeNonExcludedLimitedPkg: String? = null
        val idlePauseOn = IdlePauseDetector.isEnabled(context)
        val canShowChooser = Settings.canDrawOverlays(context) || UrlBarGamingWatcher.isWorking(context)
        val adultSessionTarget = SharedAppSessionManager.getActiveAdultSession(context, nowElapsed)
            ?.let { SharedAppSessionManager.canonicalTargetKey(it.targetKey) }

        val savedRuntime = runtimeStates ?: RuleRuntimeStore.load(context, nowElapsed)
        val runtimeByRule = savedRuntime.filterKeys { id -> enabledRules.any { it.ruleId == id } }.toMutableMap()
        // One countdown is shown for all rules: the one that ends first.
        var countdown: LiveCountdown? = null

        var launchPrompt: LaunchPrompt? = null
        var chooser: SharedChooser? = null
        var sawLimitedApp = activeWebGameTag != null
        val (appPasses, allTimers) = dao.getActiveTimers().partition { it.timerType == "APP_PASS" }
        // A pass opens its app in every limit that the app is in.
        val appPassTimers = expireRuleTimers(dao, appPasses, nowUtc, nowElapsed)
        val appPassTargets = appPassTimers.mapTo(mutableSetOf()) { it.packageName }
        var appPassAnnounced = false
        var youtubeHeld = false
        val webAppsNow = mutableSetOf<String>()
        for (rule in enabledRules) {
            val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
            val rows = dao.getMembersForRule(rule.ruleId)
            val baseMembers = limitedAppsOf(rule, rows, visiblePackages)
            webAppsNow += webAppsOf(rows)
            val includeWebTarget = activeWebGameTag != null && (
                // Websites belong to the daily limit. A separate limit counts only the apps that were chosen for it.
                rule.ruleId == DEFAULT_GAMES_POOL_ID ||
                    (SharedAppSessionManager.isSharedTarget(activeWebGameTag) && "com.google.android.youtube" in baseMembers)
                )
            val members = if (includeWebTarget) baseMembers + activeWebGameTag!! else baseMembers
            if (members.isEmpty()) continue
            if (visiblePackages.any { it in members }) sawLimitedApp = true

            val currentUsage = UsageAccumulator.current(dao, rule.ruleId, cycleKey)
            val validTimers = expireRuleTimers(dao, allTimers.filter { it.ruleId == rule.ruleId }, nowUtc, nowElapsed)
            val hasActivePass = validTimers.any { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" }
            val studySprintActive = validTimers.any { it.timerType == "STUDY_SPRINT" }
            val allowance = GrantsLedger.allowance(context, rule, nowUtc)
            val isSleepNow = ScheduleAndBurstEngine.isWithinSchedule(sleepSchedule, nowUtc)
            val isScheduledLock = allowance.lockNow || isSleepNow ||
                ScheduleAndBurstEngine.isWithinSchedule(studySchedule, nowUtc) ||
                studySprintActive
            if ((studySprintActive || allowance.lockNow) &&
                (rule.ruleId == DEFAULT_GAMES_POOL_ID || YOUTUBE_APP in baseMembers)
            ) youtubeHeld = true
            if (rule.ruleId == DEFAULT_GAMES_POOL_ID) {
                val usedMinutes = (currentUsage?.usedMs ?: 0L) / 60_000L
                val resolved = GuardStatusResolver.resolve(
                    rule = rule,
                    allowance = allowance,
                    usedMs = currentUsage?.usedMs ?: 0L,
                    timers = validTimers,
                    schedules = listOf(sleepSchedule, studySchedule),
                    isParentMode = parentModeOn,
                    parentModeUntilUtc = if (parentModeOn) ParentModeManager.expiresAtUtc(context, nowUtc, nowElapsed) else null,
                    nowUtc = nowUtc,
                    usage = currentUsage
                )
                // The budget too: extra time changes what the widget shows while the status stays "available".
                refreshWidgetOnChange(
                    context,
                    "$cycleKey|$usedMinutes|${allowance.effectiveBudgetMs}|${resolved::class.simpleName}|${resolved.untilUtc}"
                )
            }
            if (hasActivePass && !studySprintActive && !allowance.lockNow) {
                countdown = evaluateActivePassCountdown(
                    context = context, dao = dao, nm = nm, rule = rule, cycleKey = cycleKey,
                    members = members, onScreen = onScreen, validTimers = validTimers,
                    allowance = allowance, currentUsage = currentUsage, isScheduledLock = isScheduledLock,
                    isInteractive = isInteractive, isKeyguardLocked = isKeyguardLocked,
                    adultSessionTarget = adultSessionTarget, foregroundPkg = foregroundPkg,
                    interruptionFilter = interruptionFilter, nowUtc = nowUtc, nowElapsed = nowElapsed,
                    currentCountdown = countdown
                )
                continue
            }

            val cooldownActive = validTimers.any { it.timerType == "COOLDOWN" }
            val runtime = runtimeByRule[rule.ruleId] ?: RuleRuntimeState()
            val effectiveBudgetMs = allowance.effectiveBudgetMs
            val effectiveRule = if (effectiveBudgetMs != rule.dailyBudgetMs) {
                rule.copy(dailyBudgetMs = effectiveBudgetMs)
            } else rule

            val remainingMsForShared = allowance.remainingMs(currentUsage?.usedMs ?: 0L)
            val sharedModeActive = SharedAppSessionManager.isSharedModeActive(context)
            policyInputs += RuleLockInput(
                ruleId = rule.ruleId,
                members = members,
                exemptMembers = members.filterTo(mutableSetOf()) { pkg ->
                    isCountOnlyTarget(context, pkg) ||
                        (parentModeOn && (SharedAppSessionManager.isSharedTarget(pkg) || UrlBarGamingWatcher.isBrowser(pkg))) ||
                        (!studySprintActive && !allowance.lockNow && isPackageCoveredByAppPass(pkg, appPassTargets)) ||
                        // Shared apps are handled by the chooser, which offers an Adult Session even at 0m.
                        (sharedModeActive && SharedAppSessionManager.isSharedTarget(pkg) &&
                            (SharedAppSessionManager.canonicalTargetKey(pkg) == adultSessionTarget ||
                                (canShowChooser && !cooldownActive)))
                },
                usedMs = currentUsage?.usedMs ?: 0L,
                effectiveBudgetMs = effectiveBudgetMs,
                saveGraceUsed = currentUsage?.saveGraceUsed ?: false,
                hasActivePass = hasActivePass,
                studySprintActive = studySprintActive,
                cooldownActive = cooldownActive,
                scheduledLock = isScheduledLock,
                lockNow = allowance.lockNow,
                saveGraceBudgetMs = currentUsage?.saveGraceBudgetMs ?: 0L
            )
            // Nobody plays while the launch dialog covers the game, even if its window is still listed.
            var effectiveVisiblePackages = visiblePackages - setOfNotNull(GameLaunchPromptManager.packageBehindPrompt(nowElapsed))
            if (parentModeOn) {
                effectiveVisiblePackages = effectiveVisiblePackages.filterNotTo(mutableSetOf()) { pkg ->
                    SharedAppSessionManager.isSharedTarget(pkg) || UrlBarGamingWatcher.isBrowser(pkg)
                }
            }
            if (!studySprintActive && !allowance.lockNow && appPassTargets.isNotEmpty()) {
                val appPassActivePkgs = effectiveVisiblePackages.filter { pkg ->
                    pkg in members && isPackageCoveredByAppPass(pkg, appPassTargets)
                }
                if (appPassActivePkgs.isNotEmpty()) {
                    effectiveVisiblePackages = effectiveVisiblePackages - appPassActivePkgs.toSet()
                    val firstApp = appPassActivePkgs.first()
                    val matchingPass = appPassTimers.filter { isPackageCoveredByAppPass(firstApp, setOf(it.packageName)) }
                        .maxByOrNull { it.expiresAtUtc }
                    if (matchingPass != null && !appPassAnnounced && isInteractive && !isKeyguardLocked && !callActive) {
                        appPassAnnounced = true
                        val left = matchingPass.expiresAtUtc - nowUtc
                        if (left in 1L..5 * 60_000L) {
                            dispatchWarningOnce(
                                context, dao, nm, rule.ruleId, cycleKey, firstApp, if (left <= 60_000L) 1 else 5,
                                suppressedByDnd = SessionEnforcementEngine.isDndActive(interruptionFilter),
                                nowUtc = nowUtc, nowElapsed = nowElapsed,
                                kind = TimeCue.EXTRA_TIME, period = matchingPass.expiresAtUtc.toString(), remainingMs = left
                            )
                        }
                        if (left > 0L && left < (countdown?.remainingMs ?: Long.MAX_VALUE)) {
                            countdown = LiveCountdown(firstApp, left, inSaveGrace = false, endsWith = "Extra time left")
                        }
                    }
                }
            }
            // Handle per-device Count-Only targets (e.g. YouTube tracked in SessionTimeline without closing/locking).
            val countOnlyActive = effectiveVisiblePackages.filter { pkg ->
                pkg in members && isCountOnlyTarget(context, pkg)
            }
            if (countOnlyActive.isNotEmpty()) {
                if (isInteractive && !isKeyguardLocked && deltaMs > 0L) {
                    countOnlyActive.forEach { countPkg ->
                        val key = "${rule.ruleId}|$cycleKey|$countPkg"
                        val prevSeen = countOnlyLastSeenByPkg[key] ?: 0L
                        val startMs = if (prevSeen == 0L || (nowElapsed - prevSeen) > 10_000L) {
                            (nowElapsed - deltaMs).coerceAtLeast(0L)
                        } else {
                            countOnlyWindowStartByPkg[key] ?: (nowElapsed - deltaMs).coerceAtLeast(0L)
                        }
                        countOnlyWindowStartByPkg[key] = startMs
                        countOnlyLastSeenByPkg[key] = nowElapsed
                        val accumulated = (countOnlyAccMsByPkg[key] ?: 0L) + deltaMs
                        if (accumulated >= 30_000L) {
                            countOnlyAccMsByPkg[key] = 0L
                            countOnlyWindowStartByPkg[key] = nowElapsed
                            dao.insertUsageJournal(
                                LockUsageJournalEntity(
                                    ruleId = rule.ruleId,
                                    cycleKey = cycleKey,
                                    packageName = countPkg,
                                    userSerial = ReinstallGuard.currentUserSerial(context),
                                    bootId = "runtime",
                                    startElapsedMs = startMs,
                                    endElapsedMs = nowElapsed,
                                    deltaMs = accumulated,
                                    source = journalSource(context, "COUNT_ONLY", countPkg, urlMatch),
                                    recordedAtUtc = nowUtc
                                )
                            )
                        } else {
                            countOnlyAccMsByPkg[key] = accumulated
                        }
                    }
                }
                effectiveVisiblePackages = effectiveVisiblePackages - countOnlyActive.toSet()
            }

            val sharedTarget = effectiveVisiblePackages.sortedBy { it in playingInBackground }.firstOrNull { pkg ->
                SharedAppSessionManager.isSharedTarget(pkg) && pkg in members
            }
            if (sharedTarget != null && isInteractive && !isKeyguardLocked) {
                when (
                    SharedAppSessionManager.evaluateSharedTarget(
                        sharedModeActive = sharedModeActive,
                        targetKey = sharedTarget,
                        remainingBudgetMs = remainingMsForShared,
                        isScheduledLock = isScheduledLock,
                        nowElapsedMs = nowElapsed,
                        context = context
                    )
                ) {
                    SharedGateDecision.ALLOW_ADULT_UNCOUNTED -> {
                        val canonicalShared = SharedAppSessionManager.canonicalTargetKey(sharedTarget)
                        effectiveVisiblePackages = effectiveVisiblePackages.filterNot { pkg ->
                            SharedAppSessionManager.canonicalTargetKey(pkg) == canonicalShared
                        }.toSet()
                    }
                    SharedGateDecision.SHOW_CHOOSER,
                    SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO -> {
                        val remMin = (remainingMsForShared / 60_000L).toInt().coerceAtLeast(0)
                        val zeroBudget = isScheduledLock || remainingMsForShared <= 0L
                        if (sharedTarget in playingInBackground) {
                            if (zeroBudget || cooldownActive) {
                                pauseInBackground += sharedTarget
                                effectiveVisiblePackages = effectiveVisiblePackages - sharedTarget
                            }
                        } else if (cooldownActive) {
                            // A break: the lock screen below says when it ends. The chooser would offer time that is not there.
                        } else if (!drillModeEnabled && (Settings.canDrawOverlays(context) || UrlBarGamingWatcher.isWorking(context))) {
                            // An app can be in several rules. The one that allows the least decides what the page says.
                            val found = SharedChooser(rule.ruleId, sharedTarget, remMin, zeroBudget)
                            if (chooser.let { it == null || found.minutesToOffer < it.minutesToOffer }) chooser = found
                            val canonicalShared = SharedAppSessionManager.canonicalTargetKey(sharedTarget)
                            effectiveVisiblePackages = effectiveVisiblePackages.filterNot { pkg ->
                                SharedAppSessionManager.canonicalTargetKey(pkg) == canonicalShared
                            }.toSet()
                        }
                    }
                    SharedGateDecision.ALLOW_CHILD_COUNTED,
                    SharedGateDecision.NOT_SHARED -> Unit
                }
            }

            val visibleIdleCandidate = effectiveVisiblePackages.firstOrNull {
                it in members && idlePauseOn && IdlePauseDetector.canBeLeftIdle(context, it)
            }
            if (!isScheduledLock && visibleIdleCandidate != null && activeNonExcludedLimitedPkg == null) {
                activeNonExcludedLimitedPkg = visibleIdleCandidate
            }
            val phoneLeftIdle = isInteractive && !isKeyguardLocked && !callActive &&
                visibleIdleCandidate != null &&
                IdlePauseDetector.isPhoneLeftIdle(context, visibleIdleCandidate)
            if (phoneLeftIdle && visibleIdleCandidate != null) {
                // Once for each game until the screen goes off.
                if (idleLoggedPackages.add(visibleIdleCandidate)) {
                    dao.insertLockEvent(
                        LockEventEntity(
                            timestampUtc = nowUtc,
                            elapsedRealtimeMs = nowElapsed,
                            bootId = "runtime",
                            ruleId = rule.ruleId,
                            packageName = visibleIdleCandidate,
                            userSerial = ReinstallGuard.currentUserSerial(context),
                            eventType = "GAME_PAUSED_IDLE",
                            detail = "Paused counting after 2m with no touch or motion",
                            metadataJson = null
                        )
                    )
                }
            }

            val tickResult = SessionEnforcementEngine.evaluateTick(
                SessionTickInput(
                    rule = effectiveRule,
                    poolUsage = currentUsage,
                    visiblePackages = effectiveVisiblePackages,
                    lockedMembers = members,
                    isInteractive = isInteractive,
                    isKeyguardLocked = isKeyguardLocked,
                    interruptionFilter = interruptionFilter,
                    continuousSessionMs = runtime.sessionMs,
                    gapSinceLastActiveMs = runtime.gapMs(nowElapsed),
                    cooldownActive = cooldownActive,
                    deltaMs = deltaMs,
                    phoneLeftIdle = phoneLeftIdle,
                    callActive = callActive && !(isSplitScreen && besideCall.any { it in members })
                )
            )

            if (!tickResult.pauseCounting && !isScheduledLock && deltaMs > 0L) {
                runtimeByRule[rule.ruleId] = runtime.plus(deltaMs, tickResult.resetContinuousSession, nowElapsed, nowUtc)
                val graceIsOver = tickResult.action == EnforcementAction.LOCKED_BUDGET_EXHAUSTED ||
                    (currentUsage?.usedMs ?: 0L) + deltaMs >= effectiveRule.dailyBudgetMs + SessionEnforcementEngine.SAVE_GRACE_MS
                val journalEntry = tickResult.triggeringPackage?.let { trigPkg ->
                    LockUsageJournalEntity(
                        ruleId = rule.ruleId,
                        cycleKey = cycleKey,
                        packageName = trigPkg,
                        userSerial = ReinstallGuard.currentUserSerial(context),
                        bootId = "runtime",
                        startElapsedMs = (nowElapsed - deltaMs).coerceAtLeast(0L),
                        endElapsedMs = nowElapsed,
                        deltaMs = deltaMs,
                        source = journalSource(context, "TICK", trigPkg, urlMatch),
                        recordedAtUtc = nowUtc
                    )
                }
                UsageAccumulator.add(
                    UsageDelta(
                        rule.ruleId, cycleKey, deltaMs, nowUtc,
                        graceBudgetMs = effectiveRule.dailyBudgetMs.takeIf { graceIsOver },
                        journal = listOfNotNull(journalEntry)
                    ),
                    nowElapsed
                )
                if (graceIsOver && currentUsage?.saveGraceUsed != true) saveUsage(context, dao)
            } else if (tickResult.resetContinuousSession) {
                runtimeByRule[rule.ruleId] = runtime.copy(sessionMs = 0L, sessionStartUtc = 0L)
            }

            if (tickResult.startCooldown && rule.cooldownMinutes > 0) {
                persistCooldownTimer(dao, rule, nowUtc, nowElapsed)
            }

            val suppressNudges = !isInteractive || isKeyguardLocked || isScheduledLock ||
                SharedAppSessionManager.getActiveAdultSession(context, nowElapsed) != null ||
                isCallActive(context, foregroundPkg)

            // The two minutes for saving start: say so once, because the timer on the lock screen is easy to miss.
            val inSaveGrace = tickResult.action == EnforcementAction.SAVE_GRACE_ACTIVE
            val cueMinutes = if (inSaveGrace) 0 else tickResult.warningMinutesLeft
            if (!suppressNudges && cueMinutes != null && tickResult.triggeringPackage != null) {
                dispatchWarningOnce(
                    context = context,
                    dao = dao,
                    nm = nm,
                    ruleId = rule.ruleId,
                    cycleKey = cycleKey,
                    packageName = tickResult.triggeringPackage,
                    minutesLeft = cueMinutes,
                    suppressedByDnd = SessionEnforcementEngine.isDndActive(interruptionFilter),
                    nowUtc = nowUtc,
                    nowElapsed = nowElapsed,
                    kind = if (tickResult.isSessionWarning) TimeCue.BREAK else TimeCue.TODAY,
                    // Extra time makes the day longer, and then its end is announced again.
                    period = if (tickResult.isSessionWarning) {
                        runtimeByRule[rule.ruleId]?.sessionStartUtc.toString()
                    } else {
                        (effectiveBudgetMs / 60_000L).toString()
                    },
                    remainingMs = tickResult.playableMs
                )
            }

            if (!suppressNudges && !tickResult.pauseCounting && tickResult.triggeringPackage != null) {
                val usedTotal = (currentUsage?.usedMs ?: 0L) + deltaMs
                val endsAtUsedMs = effectiveRule.dailyBudgetMs + if (inSaveGrace) SessionEnforcementEngine.SAVE_GRACE_MS else 0L
                val leftToday = endsAtUsedMs - usedTotal
                val breakFirst = tickResult.sessionRemainingMs < leftToday
                val left = minOf(leftToday, tickResult.sessionRemainingMs)
                if (left > 0L && left < (countdown?.remainingMs ?: Long.MAX_VALUE)) {
                    countdown = LiveCountdown(
                        tickResult.triggeringPackage, left, inSaveGrace, if (breakFirst) "Until your next break" else TIME_LEFT_TODAY
                    )
                }
            }

            if (tickResult.triggeringPackage != null && tickResult.action != EnforcementAction.NONE) {
                _liveBanner.value = LiveLockoutBanner(
                    ruleId = rule.ruleId,
                    packageName = tickResult.triggeringPackage,
                    action = tickResult.action,
                    remainingBudgetMs = tickResult.remainingBudgetMs,
                    warningMinutesLeft = tickResult.warningMinutesLeft
                )
            }

            // Only a real opening of a limited app counts: not a session without limits, and not another try during a break,
            // which would push the promised end of that break further away.
            val launchBurstTriggered = if (foregroundPkg != null && foregroundPkg != lastObservedForegroundPkg &&
                foregroundPkg in members && foregroundPkg in effectiveVisiblePackages && !cooldownActive && !isScheduledLock
            ) {
                burstThisTick ?: ScheduleAndBurstEngine.recordLaunchAndCheckBurst(foregroundPkg, nowElapsed).also { burstThisTick = it }
            } else false
            if (launchBurstTriggered) {
                val burstRule = if (effectiveRule.cooldownMinutes > 0) effectiveRule else effectiveRule.copy(cooldownMinutes = 5)
                persistCooldownTimer(dao, burstRule, nowUtc, nowElapsed, cause = "Opened many times in a short time")
            }

            val opened = tickResult.triggeringPackage
            // A game beside or behind the app in use was not opened just now.
            if (rule.ruleId == DEFAULT_GAMES_POOL_ID && !suppressNudges && !drillModeEnabled && canShowChooser &&
                !tickResult.pauseCounting && tickResult.action != EnforcementAction.SAVE_GRACE_ACTIVE &&
                opened != null && (opened == foregroundPkg || foregroundPkg == null || opened == activeWebGameTag) &&
                opened !in UrlBarGamingWatcher.pictureInPicturePackages &&
                GameLaunchPromptManager.shouldShowLaunchPrompt(
                    context, opened, tickResult.remainingBudgetMs, isScheduledLock, nowElapsed
                )
            ) {
                val breakAfterMs = tickResult.sessionRemainingMs.takeIf { it < tickResult.remainingBudgetMs && rule.cooldownMinutes > 0 }
                launchPrompt = LaunchPrompt(
                    opened, tickResult.remainingBudgetMs, effectiveBudgetMs, breakAfterMs ?: 0L, rule.cooldownMinutes
                )
            }

            val isLocked = tickResult.action == EnforcementAction.LOCKED_BUDGET_EXHAUSTED ||
                tickResult.action == EnforcementAction.LOCKED_SESSION_COOLDOWN ||
                (isScheduledLock && tickResult.triggeringPackage != null) ||
                launchBurstTriggered
            if (isLocked) {
                rulesLockedThisTick += rule.ruleId
                cancelTimeCue(context)
                val targetPkg = tickResult.triggeringPackage ?: foregroundPkg
                if (targetPkg != null && targetPkg in playingInBackground) {
                    pauseInBackground += targetPkg
                } else if (!drillModeEnabled && targetPkg != null) {
                    val customReason = when {
                        allowance.lockNow -> "Paused by a parent"
                        isSleepNow -> "${sleepSchedule.name} — resumes at ${formatMinuteOfDay(sleepSchedule.endMinuteOfDay)}"
                        else -> null
                    }
                    enforcedThisTick[targetPkg] = rule.ruleId
                    enforceLockOnPackage(context, rule.ruleId, targetPkg, nowUtc, customReason, foregroundPkg)
                }
            }
        }
        limitedAppVisible = sawLimitedApp
        limitedWebApps = webAppsNow
        val youtubePassLeftMs = if (youtubeHeld) 0L else appPassTimers
            .filter { appPassKey(it.packageName) == SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY }
            .maxOfOrNull { it.expiresAtUtc - nowUtc } ?: 0L
        publishYoutubePass(if (youtubePassLeftMs > 0L) nowElapsed + youtubePassLeftMs else 0L)
        handleRingingOrIdleOverlay(
            context = context,
            callActive = callActive,
            callRinging = callRinging,
            isInteractive = isInteractive,
            isKeyguardLocked = isKeyguardLocked,
            isSplitScreen = isSplitScreen,
            hasLiveAccessibility = hasLiveAccessibility,
            foregroundPkg = foregroundPkg,
            activeWebGameTag = activeWebGameTag,
            urlMatchBrowserPkg = urlMatch?.browserPackage,
            policyInputs = policyInputs,
            enforcedThisTick = enforcedThisTick,
            activeNonExcludedLimitedPkg = activeNonExcludedLimitedPkg,
            nowUtc = nowUtc,
            nowElapsed = nowElapsed
        )
        // Our own dialogs, the keyboard and a locked screen lie on top of a game without closing it.
        if (foregroundPkg != null && !SharedAppSessionManager.isTransientSystemOrIme(foregroundPkg, context.packageName)) {
            lastObservedForegroundPkg = foregroundPkg
        }
        runtimeStates = runtimeByRule
        UsageAccumulator.countedUntil = CountedUntil.now(context, nowElapsed)
        if (!sawLimitedApp || !isInteractive) saveUsage(context, dao)
        else if (UsageAccumulator.flushIfDue(dao, nowElapsed)) saveRuntimeStates(context)
        countdown?.let {
            updateLiveCountdownNotification(
                context = context,
                nm = nm,
                appLabel = getHumanAppLabel(context, it.packageName),
                remainingMs = it.remainingMs,
                inSaveGrace = it.inSaveGrace,
                isTwoPhone = ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED,
                endsWith = it.endsWith
            )
        } ?: cancelLiveCountdownNotification(context)
        val desired = LockStateEngine.computeDesired(policyInputs, rulesLockedThisTick, enforcedThisTick)
        publishAndReconcile(context, dao, desired, pauseInBackground)

        // After all rules too: one page for the app, and none over the lock screen of another rule.
        chooser?.takeIf { enforcedThisTick.isEmpty() }?.let { BlockerLauncher.launch(context, it.intent(context)) }

        // Decided after all rules, so that a dialog never replaces the lock screen of another rule.
        val prompt = launchPrompt?.let { found ->
            // A separate limit can end sooner than the day. Then its time is the one that counts for this app.
            policyInputs.filter { found.packageName in it.members }.minByOrNull { it.effectiveBudgetMs - it.usedMs }
                ?.takeIf { it.ruleId != DEFAULT_GAMES_POOL_ID && it.effectiveBudgetMs - it.usedMs < found.remainingMs }
                ?.let { LaunchPrompt(found.packageName, (it.effectiveBudgetMs - it.usedMs).coerceAtLeast(0L), it.effectiveBudgetMs, 0L, 0) }
                ?: found
        }?.takeIf { it.packageName !in desired.packages && enforcedThisTick.isEmpty() && chooser == null }
        if (foregroundPkg != null && foregroundPkg != context.packageName && foregroundPkg != openedPkg) {
            openedPkg = foregroundPkg
            val limited = policyInputs.any { foregroundPkg in it.members && foregroundPkg !in it.exemptMembers }
            if (mindfulPauseEnabled && !drillModeEnabled && limited && canShowChooser &&
                foregroundPkg !in desired.packages && isInteractive && !isKeyguardLocked && !isCallActive(context, foregroundPkg)
            ) {
                // One dialog per opening. The pause also shows the time that is left.
                prompt?.let { GameLaunchPromptManager.markAcknowledged(it.packageName, nowElapsed) }
                showMindfulPause(context, foregroundPkg, prompt)
                return
            }
        }
        prompt?.let { showLaunchPrompt(context, it, nowElapsed) }
    }

    private class SharedChooser(val ruleId: String, val target: String, val remainingMin: Int, val isResting: Boolean) {
        val minutesToOffer = if (isResting) -1 else remainingMin

        fun intent(context: Context): Intent = Intent(context, LockedAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(LockedAppActivity.EXTRA_RULE_ID, ruleId)
            putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, target)
            putExtra(LockedAppActivity.EXTRA_REASON, if (isResting) RESTING_REASON else "Time for this app counts toward today's limit.")
            putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
            putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, remainingMin)
            putExtra(LockedAppActivity.EXTRA_SHARED_ZERO_BUDGET, isResting)
        }
    }

    private class LaunchPrompt(
        val packageName: String, val remainingMs: Long, val budgetMs: Long, val breakAfterMs: Long, val breakMinutes: Int
    ) {
        fun putInto(intent: Intent) {
            intent.putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, (remainingMs / 60_000L).toInt())
            intent.putExtra(LockedAppActivity.EXTRA_BUDGET_MINUTES, (budgetMs / 60_000L).toInt())
            if (breakAfterMs > 0L) {
                intent.putExtra(LockedAppActivity.EXTRA_BREAK_AFTER_MINUTES, ((breakAfterMs + 59_999L) / 60_000L).toInt())
                intent.putExtra(LockedAppActivity.EXTRA_BREAK_MINUTES, breakMinutes)
            }
        }
    }

    private fun showLaunchPrompt(context: Context, prompt: LaunchPrompt, nowElapsed: Long) {
        // Marked before the start, so a start that Android drops is not tried again on every tick.
        GameLaunchPromptManager.markAcknowledged(prompt.packageName, nowElapsed)
        BlockerLauncher.launchOptional(
            context,
            Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_RULE_ID, DEFAULT_GAMES_POOL_ID)
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, prompt.packageName)
                putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, true)
                putExtra(LockedAppActivity.EXTRA_REASON, "Time left today")
                prompt.putInto(this)
            }
        )
    }

    /** Where the time was spent, for the usage view. */
    private fun journalSource(context: Context, base: String, packageName: String, page: UrlMatchObservation?): String =
        UsageSessionAggregator.encodeSource(
            base = base,
            browserLabel = page?.takeIf { packageName.startsWith("webgame:") }?.let { getHumanAppLabel(context, it.browserPackage) },
            domain = page?.matchedDomain,
            isPip = packageName in UrlBarGamingWatcher.pictureInPicturePackages
        )

    /** The widget shows whole minutes, so it is drawn again only when one of its numbers changes. */
    private suspend fun refreshWidgetOnChange(context: Context, shown: String) {
        if (shown == lastWidgetState) return
        lastWidgetState = shown
        com.omniguard.app.GuardWidgetProvider.requestUpdate(context)
        runCatching { ChildStatusPublisher.onChange(context) }
    }

    private fun showMindfulPause(context: Context, packageName: String, timeLeft: LaunchPrompt?) {
        BlockerLauncher.launch(
            context,
            Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, packageName)
                putExtra(LockedAppActivity.EXTRA_REASON, "Take a 10-second breath")
                putExtra(LockedAppActivity.EXTRA_MINDFUL_PAUSE, true)
                timeLeft?.putInto(this)
            }
        )
    }

    /** Publishes the desired state to the watchers, then undoes every lock that state no longer asks for. */
    private suspend fun publishAndReconcile(
        context: Context, dao: LockDao, desired: DesiredLockState, pauseInBackground: Set<String> = emptySet()
    ) {
        // The next lock of an app that was open in between is a new event.
        lastEnforcementByPkg.keys.retainAll(desired.packages)
        NotificationSnoozeRegistry.snoozedPackages = desired.packages
        lockedRuleByPackage = desired.ruleByPackage
        currentlyLockedPackages = desired.packages
        // Practice mode shows what would be locked but must not leave anything suspended.
        reconcileSuspensions(context, dao, if (drillModeEnabled) emptySet() else desired.packages)
        com.omniguard.app.GuardNotificationListenerService.pausePlayback(
            if (drillModeEnabled) emptySet() else desired.packages + pauseInBackground
        )
    }

    /** How long the apps of each rule were used in a row. Saved together with the usage. */
    private var runtimeStates: Map<String, RuleRuntimeState>? = null
    private var savedRuntimeStates: Map<String, RuleRuntimeState>? = null

    private fun saveRuntimeStates(context: Context) {
        val states = runtimeStates ?: return
        if (states == savedRuntimeStates) return
        RuleRuntimeStore.save(context, states)
        savedRuntimeStates = states
    }

    /** Writes down what was counted. Called when counting stops: nobody plays, the screen goes off or the service ends. */
    suspend fun saveUsage(context: Context, dao: LockDao = AppDatabase.getInstance(context).lockDao()) {
        UsageAccumulator.flush(dao)
        saveRuntimeStates(context)
    }

    private var reconciler: SuspensionReconciler? = null

    private fun reconcilerFor(context: Context, dao: LockDao): SuspensionReconciler =
        reconciler ?: context.applicationContext.let { app ->
            SuspensionReconciler(
                releaser = PlatformSuspensionReleaser(app, dao),
                isInstalled = { pkg ->
                    try {
                        app.packageManager.getApplicationInfo(pkg, 0)
                        true
                    } catch (_: PackageManager.NameNotFoundException) {
                        false
                    }
                }
            ).also { reconciler = it }
        }

    @androidx.annotation.VisibleForTesting
    internal fun resetReconcilerForTest() {
        reconciler = null
        runtimeStates = null
        savedRuntimeStates = null
        lastEnforcementByPkg.clear()
        lastTickElapsedMs = 0L
        lastTickCounted = true
        screenOffAtElapsedMs = 0L
        foregroundCursor = ForegroundEventCursor()
        openedPkg = null
        enrollmentCheckedFor = null
        webAppHosts = null
        limitedWebApps = null
        shownWhilePaused = emptySet()
        UsageCatchUp.resetForTest()
        OpenPageMemory.resetForTest()
        lastObservedForegroundPkg = null
        lastWidgetState = null
    }

    /** Returns how many suspensions and picture-in-picture changes were undone. */
    private suspend fun reconcileSuspensions(
        context: Context,
        dao: LockDao,
        desiredLocked: Set<String>,
        ignoreBackoff: Boolean = false
    ): Int {
        val worker = reconcilerFor(context, dao)
        val released = worker.reconcile(
            dao = dao,
            desiredLocked = desiredLocked,
            nowUtc = System.currentTimeMillis(),
            nowElapsedMs = SystemClock.elapsedRealtime(),
            ignoreBackoff = ignoreBackoff
        )
        return released.size + worker.restorePip(
            dao = dao,
            desiredLocked = desiredLocked,
            executor = PrivilegedShellExecutor,
            executorAvailable = PrivilegedShellExecutor::isAvailable,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            ignoreBackoff = ignoreBackoff
        )
    }

    private suspend fun enforceLockOnPackage(
        context: Context,
        ruleId: String,
        packageName: String,
        nowUtc: Long,
        reasonOverride: String? = null,
        foregroundPkg: String? = packageName
    ) {
        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val canSuspend = !packageName.startsWith("webgame:") && packageName != INSTANT_APP

        if (isCallActive(context, foregroundPkg)) {
            // One row per call, not one per tick.
            if (callYieldLoggedFor != packageName) {
                callYieldLoggedFor = packageName
                dao.insertLockEvent(
                    LockEventEntity(
                        timestampUtc = nowUtc,
                        elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                        bootId = "runtime",
                        ruleId = ruleId,
                        packageName = packageName,
                        userSerial = userSerial,
                        eventType = "OVERLAY_YIELDED_CALL_ACTIVE",
                        detail = "Auto-yielded during active/ringing phone call",
                        metadataJson = null
                    )
                )
            }
            return
        }
        callYieldLoggedFor = null

        val lockScreen = Intent(context, LockedAppActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(LockedAppActivity.EXTRA_RULE_ID, ruleId)
            putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, packageName)
            putExtra(LockedAppActivity.EXTRA_REASON, reasonOverride ?: RESTING_REASON)
        }
        val newlyLocked = packageName !in currentlyLockedPackages
        val enforcementDetail: String
        if (canSuspend && DeviceOwnerEnforcer.isDeviceOwner(context)) {
            val suspended = LockoutEnforcer.suspendAsDeviceOwnerWithJournal(
                context, dao, ruleId, packageName, userSerial, nowUtc
            )
            enforcementDetail = if (suspended) "T2_DEVICE_OWNER_SUSPEND" else "T2_DEVICE_OWNER_FAILED"
            // Android closes a suspended app without a word. Say once why, until when, and what can be done.
            if (!suspended) BlockerLauncher.launch(context, lockScreen)
            else if (newlyLocked) BlockerLauncher.launchOptional(context, lockScreen)
        } else if (canSuspend && PrivilegedShellExecutor.isAvailable()) {
            LockoutEnforcer.suspendPackageWithJournal(
                context = context,
                dao = dao,
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                bootId = "runtime",
                executor = PrivilegedShellExecutor
            )
            LockoutEnforcer.forceStopAfterGrace(dao, ruleId, packageName, userSerial, "runtime", PrivilegedShellExecutor)
            runCatching {
                val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
                val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                val priorMode = if (appOps != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_PICTURE_IN_PICTURE, uid, packageName)
                } else {
                    0
                }
                LockoutEnforcer.ignorePipWithJournal(dao, packageName, uid, priorMode = priorMode, executor = PrivilegedShellExecutor)
            }
            enforcementDetail = "T2_PRIVILEGED_SUSPEND"
            if (newlyLocked) BlockerLauncher.launchOptional(context, lockScreen)
        } else {
            enforcementDetail = when (BlockerLauncher.launch(context, lockScreen)) {
                BlockerLauncher.Route.OVERLAY -> "T1_REDIRECT"
                BlockerLauncher.Route.ACCESSIBILITY -> "T1_A11Y_FALLBACK"
                BlockerLauncher.Route.NONE -> "NO_OVERLAY_OR_SHIZUKU"
            }
        }
        recordEnforcementAppliedOnce(dao, nowUtc, ruleId, packageName, userSerial, enforcementDetail)
    }

    private val lastEnforcementByPkg = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun recordEnforcementAppliedOnce(
        dao: LockDao,
        nowUtc: Long,
        ruleId: String,
        packageName: String,
        userSerial: Int,
        enforcementDetail: String
    ) {
        val signature = "$ruleId|$enforcementDetail"
        if (lastEnforcementByPkg[packageName] == signature) return
        if (lastEnforcementByPkg.size > 200) lastEnforcementByPkg.clear()
        lastEnforcementByPkg[packageName] = signature
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtc,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                eventType = "ENFORCEMENT_APPLIED",
                detail = enforcementDetail,
                metadataJson = null
            )
        )
    }

    suspend fun releaseAllLocks(context: Context): Int {
        val dao = AppDatabase.getInstance(context).lockDao()
        // Rows that cannot be released now stay active, and the next tick retries them.
        val released = reconcileSuspensions(context, dao, desiredLocked = emptySet(), ignoreBackoff = true)
        lastEnforcementByPkg.clear()
        NotificationSnoozeRegistry.snoozedPackages = emptySet()
        lockedRuleByPackage = emptyMap()
        currentlyLockedPackages = emptySet()
        _liveBanner.value = null
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = System.currentTimeMillis(),
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = null,
                packageName = null,
                userSerial = null,
                eventType = "RELEASE_ALL_LOCKS",
                detail = "Released $released lock/PiP entries",
                metadataJson = null
            )
        )
        return released
    }

    suspend fun persistCooldownTimer(
        dao: LockDao,
        rule: LockRuleEntity,
        nowUtc: Long,
        nowElapsed: Long,
        cause: String = "Continuous session limit reached"
    ) {
        val cooldownMs = rule.cooldownMinutes.coerceAtLeast(1) * 60_000L
        dao.upsertTimer(
            LockTimerEntity(
                timerKey = "${rule.ruleId}:COOLDOWN",
                ruleId = rule.ruleId,
                packageName = LockPolicyEngine.UNION_PACKAGE,
                userSerial = LockPolicyEngine.UNION_USER_SERIAL,
                timerType = "COOLDOWN",
                startedAtUtc = nowUtc,
                expiresAtUtc = nowUtc + cooldownMs,
                lastActiveElapsedMs = nowElapsed,
                bootId = "runtime",
                active = true
            )
        )
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtc,
                elapsedRealtimeMs = nowElapsed,
                bootId = "runtime",
                ruleId = rule.ruleId,
                packageName = null,
                userSerial = null,
                eventType = "SESSION_COOLDOWN_STARTED",
                detail = "$cause; cooldown ${rule.cooldownMinutes}m",
                metadataJson = null
            )
        )
    }

    /** What a time reminder announces the end of. */
    enum class TimeCue { TODAY, BREAK, EXTRA_TIME }

    /**
     * Shows a reminder once for each [minutesLeft] step (10, 5, 1, or 0 for the time to save) of one [period]: a session,
     * a daily limit or a pass. The text names the real [remainingMs], because an app can be opened between two steps.
     */
    suspend fun dispatchWarningOnce(
        context: Context?,
        dao: LockDao,
        nm: NotificationManager?,
        ruleId: String,
        cycleKey: String,
        packageName: String,
        minutesLeft: Int,
        suppressedByDnd: Boolean,
        nowUtc: Long,
        nowElapsed: Long,
        kind: TimeCue = TimeCue.TODAY,
        period: String = "",
        remainingMs: Long = minutesLeft * 60_000L
    ): Boolean {
        val grantEpoch = if (context != null) getGrantEpoch(context) else 0
        val dedupKey = "$ruleId:$cycleKey:$grantEpoch:${kind.name}@$period:$minutesLeft"
        fun isOutdated(key: String) = key.startsWith("$ruleId:") && !key.startsWith("$ruleId:$cycleKey:")
        sentWarnings.removeAll(::isOutdated)
        if (!sentWarnings.add(dedupKey)) return false
        context?.let {
            val prefs = it.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
            val persisted = (prefs.getStringSet(KEY_SENT_WARNINGS, emptySet()) ?: emptySet()).filterNot(::isOutdated).toMutableSet()
            if (!persisted.add(dedupKey)) return false
            prefs.edit().putStringSet(KEY_SENT_WARNINGS, persisted).apply()
        }

        if (suppressedByDnd) {
            dao.insertLockEvent(
                LockEventEntity(
                    timestampUtc = nowUtc,
                    elapsedRealtimeMs = nowElapsed,
                    bootId = "runtime",
                    ruleId = ruleId,
                    packageName = packageName,
                    userSerial = null,
                    eventType = "WARNING_SUPPRESSED",
                    detail = "${minutesLeft}m warning left to Do Not Disturb",
                    metadataJson = null
                )
            )
        }

        if (context != null && nm != null) {
            val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (canNotify) postTimeCue(context, nm, packageName, minutesLeft, kind, remainingMs, suppressedByDnd)
        }
        return true
    }

    internal fun timeCueTitle(kind: TimeCue, remainingMs: Long): String {
        val minutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
        val shown = if (minutes == 1L) "1 minute" else "$minutes minutes"
        return when (kind) {
            TimeCue.TODAY -> "$shown left today"
            TimeCue.BREAK -> "$shown until a break"
            TimeCue.EXTRA_TIME -> "$shown of extra time left"
        }
    }

    private fun postTimeCue(
        context: Context, nm: NotificationManager, packageName: String, minutesLeft: Int, kind: TimeCue, remainingMs: Long, quiet: Boolean
    ) {
        val channel = if (minutesLeft <= 5) GuardChannels.TIME_CUE else GuardChannels.REMINDERS
        val appLabel = getHumanAppLabel(context, packageName)
        val saving = minutesLeft == 0
        val notif = NotificationCompat.Builder(context, channel.ensure(context))
            .setSmallIcon(R.drawable.ic_stat_app)
            .setContentTitle(if (saving) "Today's time is used up" else timeCueTitle(kind, remainingMs))
            .setContentText(if (saving) "$appLabel • You have 2 minutes to save." else "$appLabel • A good time to save or finish up.")
            .setAutoCancel(true)
            // Do Not Disturb decides what is seen. This only makes sure that nothing is heard.
            .setSilent(quiet)
            .setTimeoutAfter(60_000L)
            .build()
        // One id: a new reminder replaces the old one, whose number is no longer true.
        runCatching { nm.notify(TIME_CUE_NOTIF_ID, notif) }
    }

    private fun cancelTimeCue(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(TIME_CUE_NOTIF_ID) }
    }

    /**
     * Catches up on apps that came while the guard was off. Android forgets its list of changes with each restart, so
     * every installed app is looked at for the limit, and the list only says what to lock again.
     */
    suspend fun reconcileChangedPackages(context: Context) {
        UrlBarGamingWatcher.refreshBrowsers(context)
        val added = NewAppEnroller.enroll(context)
        val prefs = context.getSharedPreferences("omnimonitor_lock_sync", Context.MODE_PRIVATE)
        val boot = SharedAppSessionManager.safeBootCount(context)
        val lastSeq = if (prefs.getInt("pkg_seq_boot", -1) == boot) prefs.getInt("pkg_seq", 0) else 0
        val (newSeq, changed) = ReinstallGuard.getChangedPackagesSince(context, lastSeq)
        ReinstallGuard.lockIfClosed(context, added + changed, bootId = "sync")
        prefs.edit().putInt("pkg_seq", newSeq).putInt("pkg_seq_boot", boot).apply()
    }

    /** Entry point for tokens that arrive without a screen, such as the relay or a pasted command. */
    suspend fun applySignedParentCommand(context: Context, token: String): String {
        val outcome = QrPairingAndCommandHandler.handleScannedPayload(
            context = context,
            dao = AppDatabase.getInstance(context).lockDao(),
            rawPayload = token,
            nowUtcMs = TrustedTimeClock.now(context = context).trustedUtcMs,
            ownerAuthorized = false
        )
        return when (outcome) {
            is QrFamilyOutcome.CommandApplied -> outcome.message
            is QrFamilyOutcome.Superseded -> outcome.message
            is QrFamilyOutcome.Rejected -> "Command rejected: ${outcome.reason}"
            else -> "This is not a parent command."
        }
    }

    /**
     * Queries usage events across widened bounds (resistant to backward wall-clock tampering) and tracks all open
     * apps, so that a game in split screen cannot hide behind the other half.
     */
    internal fun resolveActivePackagesFromTransitions(
        transitions: List<UsageTransition>,
        interactiveWindowPackages: Set<String> = emptySet()
    ): Pair<String?, Set<String>> {
        val state = transitions.fold(VisibleAppsState(), VisibleAppsState::after)
        return state.latest to state.visible + interactiveWindowPackages
    }

    private fun queryVisiblePackages(context: Context, nowUtc: Long): Pair<String?, Set<String>> {
        return runCatching {
            val state = foregroundCursor.update(
                wallNowMs = WallClock.nowMs(),
                trustedNowMs = nowUtc,
                elapsedMs = SystemClock.elapsedRealtime()
            ) { start, end -> UsageEventStream.read(context, start, end)?.let { webApps(context).attribute(it, webAppGuess(context)) } }
            UrlBarGamingWatcherService.instance?.refreshVisiblePackages()
            // The accessibility service sees the windows themselves, and our own page may lie over a game that it locks.
            shownWhilePaused = if (UrlBarGamingWatcher.isRunning.value || state.latest == context.packageName) emptySet()
            else state.visibleAt(WallClock.nowMs()) - state.visible
            state.latest to state.visible + shownWhilePaused + UrlBarGamingWatcher.interactiveWindowPackages
        }.getOrDefault(null to emptySet())
    }

    private fun webApps(context: Context): WebAppHosts = webAppHosts
        ?: WebAppHosts(context.getSharedPreferences(WebAppHosts.PREFS, Context.MODE_PRIVATE)).also { webAppHosts = it }

    private fun webAppsOf(rows: List<LockRuleMemberEntity>): Set<String> =
        rows.filter { !it.excluded && GameClassifier.isWebApp(it.packageName) }.mapTo(mutableSetOf()) { it.packageName }

    /** Window titles belong to now, so they say nothing about a page that was opened long ago. */
    private fun webAppGuess(context: Context): (List<String>, Long) -> String? = { startedBefore, openedAtMs ->
        val titles = if (WallClock.nowMs() - openedAtMs > SLOW_TICK_MS) emptyList()
        else UrlBarGamingWatcher.windowTitles.filterKeys(UrlBarGamingWatcher::isBrowser).values.flatten()
        WebAppHosts.guess(startedBefore, limitedWebApps.orEmpty(), titles) { getHumanAppLabel(context, it) }
    }

    /** The apps that [rule] limits. An app opened with "Try now" belongs to the daily limit without being in its list. */
    internal fun limitedAppsOf(rule: LockRuleEntity, rows: List<LockRuleMemberEntity>, open: Set<String>): MutableSet<String> {
        val members = rows.filter { !it.excluded }.mapTo(mutableSetOf()) { it.packageName }
        if (rule.ruleId == DEFAULT_GAMES_POOL_ID && INSTANT_APP in open &&
            rows.none { it.excluded && it.packageName == INSTANT_APPS_SUPERVISOR }
        ) members += INSTANT_APP
        return members
    }

    /** Adds what was used while nobody watched. True when that includes the time since the last tick. */
    private suspend fun catchUp(
        context: Context, dao: LockDao, rules: List<LockRuleEntity>, nowUtc: Long, nowElapsed: Long
    ): Boolean {
        val found = runCatching {
            UsageCatchUp.run(context, dao, rules, nowUtc, nowElapsed, webApps(context), webAppGuess(context))
        }.getOrNull()
        if (found == null || !found.hasTime) return false
        runtimeStates = found.continueSessions(runtimeStates ?: RuleRuntimeStore.load(context, nowElapsed), rules, nowElapsed, nowUtc)
        return found.untilNow
    }
}

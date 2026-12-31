package com.omnimonitor.app.feature.lockout

import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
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
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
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

    @Volatile
    private var continuousSessionMs: Long = 0L

    @Volatile
    private var lastGameActiveElapsedMs: Long = 0L

    private val sentWarnings = mutableSetOf<String>()
    private val tickMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var lastObservedForegroundPkg: String? = null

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
            enabled = prefs.getBoolean("sleep_enabled", false)
        )
        studySchedule = studySchedule.copy(enabled = prefs.getBoolean("study_enabled", false))
        mindfulPauseEnabled = prefs.getBoolean("mindful_pause_enabled", false)
        continuousSessionMs = prefs.getLong("continuous_session_ms", 0L)
        lastGameActiveElapsedMs = prefs.getLong("last_game_active_elapsed_ms", 0L)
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

    private const val PREF_SYNC = "omnimonitor_lock_sync"
    private const val KEY_COUNT_ONLY_PACKAGES = "count_only_packages"
    private const val KEY_GRANT_EPOCH = "grant_epoch"
    private const val KEY_SENT_WARNINGS = "sent_warnings_persisted"
    private const val LIVE_TIMER_CHANNEL_ID = "omnimonitor_live_timer"
    private const val LIVE_TIMER_NOTIF_ID = 4209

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

    suspend fun grantEarnedTimeMinutes(context: Context, minutes: Int, reason: String = "earn_time"): Int {
        val safeMin = minutes.coerceIn(1, 60)
        val current = ParentCommandEngine.getHolidayGraceMinutes(context)
        ParentCommandEngine.setHolidayGraceMinutes(context, current + safeMin)
        incrementGrantEpoch(context)
        val dao = AppDatabase.getInstance(context).lockDao()
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = TrustedTimeClock.now().trustedUtcMs,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = DEFAULT_GAMES_POOL_ID,
                packageName = "*",
                userSerial = ReinstallGuard.currentUserSerial(context),
                eventType = "EARN_TIME_GRANTED",
                detail = "+${safeMin}m ($reason)",
                metadataJson = null
            )
        )
        return safeMin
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
        return ProtectedPackageGuard.shouldYieldForCall(callState, audioMode, foregroundPkg, dialer)
    }

    fun getHumanAppLabel(context: Context?, packageName: String): String {
        val canonical = SharedAppSessionManager.canonicalTargetKey(packageName)
        if (canonical == SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY) return "YouTube (Browser)"
        if (packageName.startsWith("webgame:")) return packageName.removePrefix("webgame:")
        if (context == null) return packageName
        return runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
    }

    @Volatile private var lastTimerLabel: String? = null
    @Volatile private var lastTimerInGrace: Boolean = false
    @Volatile private var lastTimerEndMs: Long = 0L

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
        isTwoPhone: Boolean
    ) {
        if (context == null || nm == null || remainingMs <= 0L) {
            cancelLiveCountdownNotification(context)
            return
        }
        val expectedEndMs = System.currentTimeMillis() + remainingMs
        if (appLabel == lastTimerLabel &&
            inSaveGrace == lastTimerInGrace &&
            kotlin.math.abs(expectedEndMs - lastTimerEndMs) < 5_000L
        ) {
            return
        }
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canNotify) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(LIVE_TIMER_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(LIVE_TIMER_CHANNEL_ID, "Focus Live Timer", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val publicNotif = NotificationCompat.Builder(context, LIVE_TIMER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Focus timer active")
            .setSilent(true)
            .build()

        val title = if (inSaveGrace) "Time's up — 2m to save & exit" else "$appLabel • Focus timer"
        val builder = NotificationCompat.Builder(context, LIVE_TIMER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(if (inSaveGrace) "Wrapping up soon" else "Daily budget countdown")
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
        builder.addAction(0, if (inSaveGrace) "Close App Now" else "Pause Now", homeIntent)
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
            builder.addAction(0, "Ask +15m", askIntent)
        }
        runCatching { nm.notify(LIVE_TIMER_NOTIF_ID, builder.build()) }.onSuccess {
            lastTimerLabel = appLabel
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
            zoneId = ZoneId.systemDefault().id,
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
            zoneId = ZoneId.systemDefault().id,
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

    suspend fun discoverInstalledGames(context: Context, ruleId: String = DEFAULT_GAMES_POOL_ID): List<DiscoveredGameApp> {
        val dao = AppDatabase.getInstance(context).lockDao()
        val pm = context.packageManager
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val existingMembers = dao.getMembersForRule(ruleId).associateBy { it.packageName }
        val dynamicProtected = ProtectedPackageGuard.collectDynamicProtectedPackages(context)

        val apps = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
        return apps.mapNotNull { info ->
            val pkg = info.packageName
            val protectedRes = ProtectedPackageGuard.isProtectedStatic(pkg, dynamicProtected, context.packageName)
            if (protectedRes.isProtected || ProtectedPackageGuard.isUntouchedEssential(pkg)) {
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
            if (cls == GameClassification.NON_GAME || cls == GameClassification.NEVER_AUTO_LOCK) {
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
            tickEnforcementLocked(context)
        }
    }

    private suspend fun tickEnforcementLocked(context: Context) {
        loadPersistedState(context)
        val db = AppDatabase.getInstance(context)
        val dao = db.lockDao()
        val enabledRules = dao.getEnabledRules()
        if (enabledRules.isEmpty()) {
            _liveBanner.value = null
            publishAndReconcile(context, dao, DesiredLockState())
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val deltaMs = if (lastTickElapsedMs in 1 until nowElapsed) {
            (nowElapsed - lastTickElapsedMs).coerceAtMost(60_000L)
        } else 0L
        lastTickElapsedMs = nowElapsed

        val nowUtc = resolveTrustedNowAndPersistAnchor(context, nowElapsed)
        runCatching { GuestVisitManager.isGuestVisitActive(context, dao, nowUtc, nowElapsed) }
        val pmPower = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val isInteractive = pmPower?.isInteractive ?: true
        val isKeyguardLocked = km?.isKeyguardLocked ?: false
        val interruptionFilter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL

        val (foregroundPkg, rawMultiWindowPkgs) = queryVisiblePackages(context, nowUtc)
        val mediaPlayingShared = com.omniguard.app.GuardNotificationListenerService.activePlayingPackages
            .filter { it in SharedAppSessionManager.SHARED_APP_PACKAGES }
        val multiWindowPkgs = rawMultiWindowPkgs + mediaPlayingShared
        val urlMatch = UrlBarGamingWatcher.lastMatch.value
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
        if (!isInteractive || isKeyguardLocked) {
            SharedAppSessionManager.onScreenOff(context)
        }
        SharedAppSessionManager.onForegroundChanged(
            context = context,
            visiblePackages = visiblePackages,
            selfPackage = context.packageName,
            nowElapsedMs = nowElapsed,
            activeWebTarget = activeWebGameTag
        )
        val policyInputs = mutableListOf<RuleLockInput>()
        val rulesLockedThisTick = mutableSetOf<String>()
        val enforcedThisTick = mutableMapOf<String, String>()
        val canShowChooser = Settings.canDrawOverlays(context) || UrlBarGamingWatcher.isServiceEnabled(context)
        val adultSessionTarget = SharedAppSessionManager.getActiveAdultSession(context, nowElapsed)
            ?.let { SharedAppSessionManager.canonicalTargetKey(it.targetKey) }

        for (rule in enabledRules) {
            val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
            val baseMembers = dao.getMembersForRule(rule.ruleId).filter { !it.excluded }.map { it.packageName }.toSet()
            val includeWebTarget = activeWebGameTag != null && (
                rule.isPoolRule ||
                    (SharedAppSessionManager.isSharedTarget(activeWebGameTag) && "com.google.android.youtube" in baseMembers)
                )
            val members = if (includeWebTarget) baseMembers + activeWebGameTag!! else baseMembers
            if (members.isEmpty()) continue

            val currentUsage = dao.getPoolUsage(rule.ruleId, cycleKey)
            val activeTimers = dao.getActiveTimers().filter { it.ruleId == rule.ruleId }
            val expiredTimers = activeTimers.filter { t ->
                val wallExpired = t.expiresAtUtc <= nowUtc
                val elapsedExpired = t.lastActiveElapsedMs > 0L && nowElapsed >= t.lastActiveElapsedMs &&
                    (t.timerType == "PASS" || t.timerType == "BREAK_GLASS")
                wallExpired || elapsedExpired
            }
            expiredTimers.forEach { dao.deactivateTimer(it.timerKey) }
            val expiredKeys = expiredTimers.map { it.timerKey }.toSet()
            val validTimers = activeTimers.filter { it.timerKey !in expiredKeys }
            val hasActivePass = validTimers.any { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" }
            val studySprintActive = validTimers.any { it.timerType == "STUDY_SPRINT" }
            if (hasActivePass && !studySprintActive) continue // Not locked: left out of policyInputs.

            val cooldownActive = validTimers.any { it.timerType == "COOLDOWN" }
            val gapSinceActive = if (lastGameActiveElapsedMs > 0L) (nowElapsed - lastGameActiveElapsedMs) else 0L
            val holidayGraceMs = if (rule.ruleId == DEFAULT_GAMES_POOL_ID) {
                ParentCommandEngine.getHolidayGraceMinutes(context) * 60_000L
            } else 0L
            val borrowAdjMs = if (rule.ruleId == DEFAULT_GAMES_POOL_ID) {
                ParentCommandEngine.getCycleBudgetAdjustmentMinutes(context, cycleKey) * 60_000L
            } else 0L
            val effectiveBudgetMs = (rule.dailyBudgetMs + holidayGraceMs + borrowAdjMs).coerceAtLeast(0L)
            val effectiveRule = if (effectiveBudgetMs != rule.dailyBudgetMs) {
                rule.copy(dailyBudgetMs = effectiveBudgetMs)
            } else rule

            val isSleepNow = ScheduleAndBurstEngine.isWithinSchedule(sleepSchedule, nowUtc)
            val isScheduledLock = isSleepNow ||
                ScheduleAndBurstEngine.isWithinSchedule(studySchedule, nowUtc) ||
                studySprintActive
            val remainingMsForShared = (effectiveBudgetMs - (currentUsage?.usedMs ?: 0L)).coerceAtLeast(0L)
            val sharedModeActive = SharedAppSessionManager.isSharedModeActive(context)
            policyInputs += RuleLockInput(
                ruleId = rule.ruleId,
                members = members,
                exemptMembers = members.filterTo(mutableSetOf()) { pkg ->
                    isCountOnlyTarget(context, pkg) ||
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
                scheduledLock = isScheduledLock
            )
            var effectiveVisiblePackages = visiblePackages
            // Handle per-device Count-Only targets (e.g. YouTube tracked in SessionTimeline without closing/locking).
            val countOnlyActive = effectiveVisiblePackages.filter { pkg ->
                (pkg in members || (sharedModeActive && pkg.startsWith("webgame:"))) &&
                    isCountOnlyTarget(context, pkg)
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
                                    source = "COUNT_ONLY",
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

            val sharedTarget = effectiveVisiblePackages.firstOrNull { pkg ->
                SharedAppSessionManager.isSharedTarget(pkg) &&
                    (pkg in members || (sharedModeActive && pkg.startsWith("webgame:")))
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
                        effectiveVisiblePackages = visiblePackages.filterNot { pkg ->
                            SharedAppSessionManager.canonicalTargetKey(pkg) == canonicalShared
                        }.toSet()
                    }
                    SharedGateDecision.SHOW_CHOOSER,
                    SharedGateDecision.SHOW_CHOOSER_LOCKED_AT_ZERO -> {
                        val remMin = (remainingMsForShared / 60_000L).toInt().coerceAtLeast(0)
                        val zeroBudget = isScheduledLock || remainingMsForShared <= 0L
                        if (!drillModeEnabled && (Settings.canDrawOverlays(context) || UrlBarGamingWatcher.isServiceEnabled(context))) {
                            val reasonText = when {
                                isScheduledLock -> "Night Quiet / Study active — Adult Session (Quick PIN) available"
                                zeroBudget -> "Daily budget reached — Adult Session (Quick PIN) available"
                                else -> "Shared app — choose how to continue"
                            }
                            val chooserIntent = Intent(context, LockedAppActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                putExtra(LockedAppActivity.EXTRA_RULE_ID, rule.ruleId)
                                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, sharedTarget)
                                putExtra(LockedAppActivity.EXTRA_REASON, reasonText)
                                putExtra(LockedAppActivity.EXTRA_SHARED_CHOOSER, true)
                                putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, remMin)
                                putExtra(LockedAppActivity.EXTRA_SHARED_ZERO_BUDGET, zeroBudget)
                            }
                            runCatching { launchBlockerIntent(context, chooserIntent) }
                            val canonicalShared = SharedAppSessionManager.canonicalTargetKey(sharedTarget)
                            effectiveVisiblePackages = visiblePackages.filterNot { pkg ->
                                SharedAppSessionManager.canonicalTargetKey(pkg) == canonicalShared
                            }.toSet()
                        }
                    }
                    SharedGateDecision.ALLOW_CHILD_COUNTED,
                    SharedGateDecision.NOT_SHARED -> Unit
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
                    continuousSessionMs = continuousSessionMs,
                    gapSinceLastActiveMs = gapSinceActive,
                    cooldownActive = cooldownActive,
                    deltaMs = deltaMs
                )
            )

            if (!tickResult.pauseCounting && !isScheduledLock && deltaMs > 0L) {
                lastGameActiveElapsedMs = nowElapsed
                continuousSessionMs = if (tickResult.resetContinuousSession) 0L else continuousSessionMs + deltaMs
                val updated = LockPolicyEngine.addUnionPoolDelta(currentUsage, rule.ruleId, cycleKey, deltaMs, nowUtc)
                val withGraceFlag = if (tickResult.action == EnforcementAction.LOCKED_BUDGET_EXHAUSTED ||
                    updated.usedMs >= effectiveRule.dailyBudgetMs + SessionEnforcementEngine.SAVE_GRACE_MS
                ) {
                    updated.copy(saveGraceUsed = true)
                } else updated
                dao.upsertPoolUsage(withGraceFlag)
                tickResult.triggeringPackage?.let { trigPkg ->
                    dao.insertUsageJournal(
                        LockUsageJournalEntity(
                            ruleId = rule.ruleId,
                            cycleKey = cycleKey,
                            packageName = trigPkg,
                            userSerial = ReinstallGuard.currentUserSerial(context),
                            bootId = "runtime",
                            startElapsedMs = (nowElapsed - deltaMs).coerceAtLeast(0L),
                            endElapsedMs = nowElapsed,
                            deltaMs = deltaMs,
                            source = "TICK",
                            recordedAtUtc = nowUtc
                        )
                    )
                }
            } else if (tickResult.resetContinuousSession) {
                continuousSessionMs = 0L
            }

            if (tickResult.startCooldown && rule.cooldownMinutes > 0) {
                persistCooldownTimer(dao, rule, nowUtc, nowElapsed)
            }

            val suppressNudges = !isInteractive || isKeyguardLocked || isScheduledLock ||
                SharedAppSessionManager.getActiveAdultSession(context, nowElapsed) != null ||
                isCallActive(context, foregroundPkg)

            if (!suppressNudges && tickResult.warningMinutesLeft != null && tickResult.triggeringPackage != null) {
                dispatchWarningOnce(
                    context = context,
                    dao = dao,
                    nm = nm,
                    ruleId = rule.ruleId,
                    cycleKey = cycleKey,
                    packageName = tickResult.triggeringPackage,
                    minutesLeft = tickResult.warningMinutesLeft,
                    suppressedByDnd = tickResult.action == EnforcementAction.WARNING_SUPPRESSED_PILL_ONLY,
                    nowUtc = nowUtc,
                    nowElapsed = nowElapsed
                )
            }

            if (!suppressNudges && !tickResult.pauseCounting && tickResult.triggeringPackage != null) {
                val usedTotal = (currentUsage?.usedMs ?: 0L) + deltaMs
                val remMs = (effectiveRule.dailyBudgetMs - usedTotal).coerceAtLeast(0L)
                val inGrace = tickResult.action == EnforcementAction.SAVE_GRACE_ACTIVE
                val timerRemMs = if (inGrace) SessionEnforcementEngine.SAVE_GRACE_MS else remMs
                if (timerRemMs > 0L) {
                    updateLiveCountdownNotification(
                        context = context,
                        nm = nm,
                        appLabel = getHumanAppLabel(context, tickResult.triggeringPackage),
                        remainingMs = timerRemMs,
                        inSaveGrace = inGrace,
                        isTwoPhone = ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED
                    )
                } else {
                    cancelLiveCountdownNotification(context)
                }
            } else if (suppressNudges || tickResult.pauseCounting) {
                cancelLiveCountdownNotification(context)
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

            val launchBurstTriggered = if (foregroundPkg != null && foregroundPkg != lastObservedForegroundPkg && foregroundPkg in members) {
                ScheduleAndBurstEngine.recordLaunchAndCheckBurst(foregroundPkg, nowElapsed)
            } else false
            if (launchBurstTriggered) {
                val burstRule = if (effectiveRule.cooldownMinutes > 0) effectiveRule else effectiveRule.copy(cooldownMinutes = 5)
                persistCooldownTimer(dao, burstRule, nowUtc, nowElapsed)
            }

            val isLocked = tickResult.action == EnforcementAction.LOCKED_BUDGET_EXHAUSTED ||
                tickResult.action == EnforcementAction.LOCKED_SESSION_COOLDOWN ||
                (isScheduledLock && tickResult.triggeringPackage != null) ||
                launchBurstTriggered
            if (isLocked) {
                rulesLockedThisTick += rule.ruleId
                val targetPkg = tickResult.triggeringPackage ?: foregroundPkg
                if (!drillModeEnabled && targetPkg != null) {
                    val customReason = if (isSleepNow) {
                        "${sleepSchedule.name} — resumes at ${formatMinuteOfDay(sleepSchedule.endMinuteOfDay)}"
                    } else null
                    enforcedThisTick[targetPkg] = rule.ruleId
                    enforceLockOnPackage(context, rule.ruleId, targetPkg, nowUtc, customReason, foregroundPkg)
                }
            }
        }
        lastObservedForegroundPkg = foregroundPkg
        context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE).edit()
            .putLong("continuous_session_ms", continuousSessionMs)
            .putLong("last_game_active_elapsed_ms", lastGameActiveElapsedMs)
            .apply()
        publishAndReconcile(context, dao, LockStateEngine.computeDesired(policyInputs, rulesLockedThisTick, enforcedThisTick))
    }

    /** Publishes the desired state to the watchers, then undoes every lock that state no longer asks for. */
    private suspend fun publishAndReconcile(context: Context, dao: LockDao, desired: DesiredLockState) {
        NotificationSnoozeRegistry.snoozedPackages = desired.packages
        lockedRuleByPackage = desired.ruleByPackage
        currentlyLockedPackages = desired.packages
        // Practice mode shows what would be locked but must not leave anything suspended.
        reconcileSuspensions(context, dao, if (drillModeEnabled) emptySet() else desired.packages)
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
        lastTickElapsedMs = 0L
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
        val isWebGame = packageName.startsWith("webgame:")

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

        val enforcementDetail: String
        if (!isWebGame && DeviceOwnerEnforcer.isDeviceOwner(context)) {
            val suspended = LockoutEnforcer.suspendAsDeviceOwnerWithJournal(
                context, dao, ruleId, packageName, userSerial, nowUtc
            )
            enforcementDetail = if (suspended) "T2_DEVICE_OWNER_SUSPEND" else "T2_DEVICE_OWNER_FAILED"
        } else if (!isWebGame && PrivilegedShellExecutor.isAvailable()) {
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
        } else if (Settings.canDrawOverlays(context)) {
            // T1 fallback: launch dedicated full-screen LockedAppActivity blocker
            val intent = Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_RULE_ID, ruleId)
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, packageName)
                putExtra(LockedAppActivity.EXTRA_REASON, reasonOverride ?: "Budget or schedule limit reached")
            }
            runCatching { context.startActivity(intent) }
            enforcementDetail = "T1_REDIRECT"
        } else {
            val intent = Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_RULE_ID, ruleId)
                putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, packageName)
                putExtra(LockedAppActivity.EXTRA_REASON, reasonOverride ?: "Budget or schedule limit reached")
            }
            enforcementDetail = if (UrlBarGamingWatcherService.launchOrGoHome(intent)) {
                "T1_A11Y_FALLBACK"
            } else {
                "NO_OVERLAY_OR_SHIZUKU"
            }
        }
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
        nowElapsed: Long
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
                detail = "Continuous session limit reached; cooldown ${rule.cooldownMinutes}m",
                metadataJson = null
            )
        )
    }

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
        nowElapsed: Long
    ): Boolean {
        val grantEpoch = if (context != null) getGrantEpoch(context) else 0
        val dedupKey = "$ruleId:$cycleKey:$grantEpoch:$minutesLeft"
        if (!sentWarnings.add(dedupKey)) return false
        context?.let {
            val prefs = it.getSharedPreferences(PREF_SYNC, Context.MODE_PRIVATE)
            val persisted = (prefs.getStringSet(KEY_SENT_WARNINGS, emptySet()) ?: emptySet()).toMutableSet()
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
                    detail = "${minutesLeft}m warning suppressed by DND (pill fallback)",
                    metadataJson = null
                )
            )
            return true
        }

        if (context != null && nm != null) {
            val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (canNotify) {
                nm.createNotificationChannel(
                    NotificationChannel("omnimonitor_lockout_warnings", "Focus Time Reminders", NotificationManager.IMPORTANCE_DEFAULT)
                )
                val appLabel = getHumanAppLabel(context, packageName)
                val title = when (minutesLeft) {
                    10 -> "10 minutes left today"
                    5 -> "5 minutes left today — Good moment to wrap up"
                    1 -> "1 minute left — Wrapping up soon"
                    0 -> "Time's up — 2m to save & exit"
                    else -> "$minutesLeft minutes left today"
                }
                val body = "$appLabel • Save your progress when you're ready."
                val notif = NotificationCompat.Builder(context, "omnimonitor_lockout_warnings")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setAutoCancel(true)
                    .build()
                nm.notify(4200 + minutesLeft, notif)
            }
        }
        return true
    }

    suspend fun reconcileChangedPackages(context: Context) {
        val prefs = context.getSharedPreferences("omnimonitor_lock_sync", Context.MODE_PRIVATE)
        val lastSeq = prefs.getInt("pkg_seq", 0)
        val (newSeq, changedPkgs) = ReinstallGuard.getChangedPackagesSince(context, lastSeq)
        if (newSeq != lastSeq) {
            prefs.edit().putInt("pkg_seq", newSeq).apply()
        }
        if (changedPkgs.isEmpty()) return

        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = ReinstallGuard.currentUserSerial(context)
        val nowUtc = TrustedTimeClock.now().trustedUtcMs
        for (pkg in changedPkgs) {
            val signer = ReinstallGuard.getSignerSha256(context, pkg)
            val identity = PackageIdentityKey(userSerial, pkg, signer)
            val defaultCycle = LockPolicyEngine.computeCycleKey(nowUtc, ZoneId.systemDefault().id, 4)
            val extraMs = (ParentCommandEngine.getHolidayGraceMinutes(context) +
                ParentCommandEngine.getCycleBudgetAdjustmentMinutes(context, defaultCycle)) * 60_000L
            val scheduledLocked = ScheduleAndBurstEngine.isWithinSchedule(sleepSchedule, nowUtc) ||
                ScheduleAndBurstEngine.isWithinSchedule(studySchedule, nowUtc)
            val decision = ReinstallGuard.handlePackageReinstalled(
                dao = dao,
                identity = identity,
                bootId = "sync",
                nowUtcMs = nowUtc,
                extraBudgetByRuleMs = mapOf(DEFAULT_GAMES_POOL_ID to extraMs),
                scheduledLocked = scheduledLocked
            ) { ruleId ->
                val rule = dao.getRule(ruleId)
                LockPolicyEngine.computeCycleKey(nowUtc, rule?.zoneId ?: ZoneId.systemDefault().id, rule?.resetHour ?: 4)
            }
            if (decision.shouldRelock) {
                if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
                    LockoutEnforcer.suspendAsDeviceOwnerWithJournal(
                        context, dao, decision.matchingRuleIds.first(), pkg, userSerial, nowUtc
                    )
                } else if (PrivilegedShellExecutor.isAvailable()) {
                    LockoutEnforcer.suspendPackageWithJournal(
                        context, dao, decision.matchingRuleIds.first(), pkg, userSerial, "sync", PrivilegedShellExecutor
                    )
                }
            }
        }
    }

    suspend fun applySignedParentCommand(context: Context, token: String): String {
        val secretB32 = ParentCommandEngine.getPairedSecretBase32(context)
            ?: return "This phone is not paired with a Primary Phone secret yet."
        val secretBytes = TotpEngine.decodeBase32(secretB32)
        val nowUtc = TrustedTimeClock.now().trustedUtcMs
        val lastSeq = ParentCommandEngine.getLastAcceptedChildSequence(context)

        return when (val res = ParentCommandEngine.verifyToken(secretBytes, token, nowUtc, lastSeq)) {
            is CommandVerifyResult.Rejected -> "Command rejected: ${res.reason}"
            is CommandVerifyResult.Valid -> {
                val cmd = res.command
                ParentCommandEngine.setLastAcceptedChildSequence(context, cmd.sequence)
                val dao = AppDatabase.getInstance(context).lockDao()
                when (cmd.type) {
                    ParentCommandType.SET_BUDGET -> {
                        val rule = dao.getRule(cmd.ruleId) ?: ensureDefaultGamesPool(context)
                        dao.upsertRule(rule.copy(dailyBudgetMs = cmd.valueMinutes * 60_000L, enabled = true, updatedAtUtc = nowUtc))
                    }
                    ParentCommandType.GRANT_PASS -> {
                        dao.upsertTimer(TimedPassAndFriction.createTimedPass(cmd.ruleId, cmd.valueMinutes, nowUtc, "parent_cmd"))
                        releaseAllLocks(context)
                    }
                    ParentCommandType.LOCK_NOW -> {
                        val rule = dao.getRule(cmd.ruleId) ?: ensureDefaultGamesPool(context)
                        dao.upsertRule(rule.copy(dailyBudgetMs = 0L, enabled = true, updatedAtUtc = nowUtc))
                    }
                    ParentCommandType.UNLOCK_ALL -> {
                        val rule = dao.getRule(cmd.ruleId) ?: ensureDefaultGamesPool(context)
                        dao.upsertRule(rule.copy(enabled = false, updatedAtUtc = nowUtc))
                        releaseAllLocks(context)
                    }
                    ParentCommandType.SET_HOLIDAY_GRACE -> {
                        ParentCommandEngine.setHolidayGraceMinutes(context, cmd.valueMinutes)
                    }
                    ParentCommandType.RELEASE_DEVICE_OWNER -> {
                        DeviceOwnerEnforcer.releaseChildHardening(
                            context,
                            clearDeviceOwner = cmd.valueMinutes == 1
                        )
                    }
                    ParentCommandType.START_GUEST_VISIT -> {
                        GuestVisitManager.startGuestVisit(context, dao, cmd.valueMinutes, nowUtc)
                    }
                    ParentCommandType.END_GUEST_VISIT -> {
                        GuestVisitManager.endGuestVisit(context, dao)
                    }
                    ParentCommandType.SET_ROLE_CHILD -> {
                        ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
                        activateChildProtectionDefaults(context)
                        startEnforcementService(context)
                    }
                    ParentCommandType.OTA_UPDATE -> {
                        dao.insertLockEvent(
                            LockEventEntity(
                                timestampUtc = nowUtc,
                                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                                bootId = "runtime",
                                ruleId = cmd.ruleId,
                                packageName = context.packageName,
                                userSerial = null,
                                eventType = "OTA_REQUESTED",
                                detail = "Remote OTA signal received (ver=${cmd.valueMinutes})",
                                metadataJson = null
                            )
                        )
                    }
                }
                dao.insertLockEvent(
                    LockEventEntity(
                        timestampUtc = nowUtc,
                        elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                        bootId = "runtime",
                        ruleId = cmd.ruleId,
                        packageName = null,
                        userSerial = null,
                        eventType = "PARENT_COMMAND_APPLIED",
                        detail = "${cmd.type.name} (${cmd.valueMinutes}m) seq=${cmd.sequence}",
                        metadataJson = null
                    )
                )
                "Applied Parent Command: ${cmd.type.name} (${cmd.valueMinutes}m)"
            }
        }
    }

    private fun resolveTrustedNowAndPersistAnchor(context: Context, nowElapsedMs: Long): Long {
        val prefs = context.getSharedPreferences("omnimonitor_lock_state", Context.MODE_PRIVATE)
        val bootCount = runCatching {
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0).toString()
        }.getOrDefault("0")
        val savedAnchor = if (prefs.contains("anchor_utc_ms")) {
            MonotonicTimeAnchor(
                anchorUtcMs = prefs.getLong("anchor_utc_ms", 0L),
                anchorElapsedMs = prefs.getLong("anchor_elapsed_ms", 0L),
                anchorBootId = prefs.getString("anchor_boot_id", "") ?: ""
            )
        } else null

        val wallNow = System.currentTimeMillis()
        val reading = TrustedTimeClock.now(
            anchor = savedAnchor,
            currentBootId = bootCount,
            elapsedRealtimeMs = nowElapsedMs,
            wallClockUtcMs = wallNow
        )
        if (reading.isNetworkSynced || savedAnchor == null || savedAnchor.anchorBootId != bootCount) {
            prefs.edit()
                .putLong("anchor_utc_ms", reading.trustedUtcMs)
                .putLong("anchor_elapsed_ms", nowElapsedMs)
                .putString("anchor_boot_id", bootCount)
                .apply()
        }
        return reading.trustedUtcMs
    }

    /**
     * Queries UsageEvents across widened bounds (resistant to backward wall-clock tampering)
     * and tracks currently resumed packages so Split-Screen / Multi-Window games cannot hide behind
     * another focused pane.
     */
    internal data class UsageTransition(
        val packageName: String,
        val className: String,
        val eventType: Int,
        val timestampMs: Long
    )

    internal fun resolveActivePackagesFromTransitions(
        transitions: List<UsageTransition>,
        interactiveWindowPackages: Set<String> = emptySet()
    ): Pair<String?, Set<String>> {
        var latestPkg: String? = null
        var latestTs = 0L
        val activeClassesByPkg = mutableMapOf<String, MutableSet<String>>()
        for (t in transitions) {
            when (t.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    activeClassesByPkg.getOrPut(t.packageName) { mutableSetOf() }.add(t.className)
                    if (t.timestampMs >= latestTs) {
                        latestTs = t.timestampMs
                        latestPkg = t.packageName
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val set = activeClassesByPkg[t.packageName]
                    if (set != null) {
                        set.remove(t.className)
                        if (set.isEmpty()) activeClassesByPkg.remove(t.packageName)
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    activeClassesByPkg.clear()
                    latestPkg = null
                }
            }
        }
        val activeSet = linkedSetOf<String>()
        activeSet.addAll(activeClassesByPkg.keys)
        if (latestPkg != null) activeSet.add(latestPkg)
        activeSet.addAll(interactiveWindowPackages)
        return latestPkg to activeSet.toSet()
    }

    private fun launchBlockerIntent(context: Context, intent: Intent) {
        val startedWithOverlay = if (Settings.canDrawOverlays(context)) {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    val opts = android.app.ActivityOptions.makeBasic().apply {
                        setPendingIntentBackgroundActivityStartMode(
                            android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    }.toBundle()
                    context.startActivity(intent, opts)
                } else {
                    context.startActivity(intent)
                }
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (startedWithOverlay) return
        if (!UrlBarGamingWatcherService.launchOrGoHome(intent)) {
            runCatching { context.startActivity(intent) }
        }
    }

    private fun queryVisiblePackages(context: Context, nowUtc: Long): Pair<String?, Set<String>> {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null to emptySet()
        val wallNow = System.currentTimeMillis()
        // 4h lookback prevents >30m continuous YouTube/game sessions from aging out of queryEvents.
        val queryStart = minOf(wallNow, nowUtc) - 14_400_000L
        val queryEnd = maxOf(wallNow, nowUtc)
        return runCatching {
            val events = usm.queryEvents(queryStart, queryEnd)
            val event = UsageEvents.Event()
            val transitions = mutableListOf<UsageTransition>()
            val seen = HashSet<String>()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val type = event.eventType
                if (type == UsageEvents.Event.ACTIVITY_RESUMED ||
                    type == UsageEvents.Event.ACTIVITY_PAUSED ||
                    type == UsageEvents.Event.ACTIVITY_STOPPED ||
                    type == UsageEvents.Event.SCREEN_NON_INTERACTIVE ||
                    type == UsageEvents.Event.KEYGUARD_SHOWN ||
                    type == UsageEvents.Event.DEVICE_SHUTDOWN
                ) {
                    val pkg = event.packageName ?: ""
                    val key = "${event.timeStamp}|$pkg|$type"
                    if (seen.add(key)) {
                        transitions += UsageTransition(
                            packageName = pkg,
                            className = event.className ?: "",
                            eventType = type,
                            timestampMs = event.timeStamp
                        )
                    }
                }
            }
            resolveActivePackagesFromTransitions(transitions, UrlBarGamingWatcher.interactiveWindowPackages)
        }.getOrDefault(null to emptySet())
    }
}

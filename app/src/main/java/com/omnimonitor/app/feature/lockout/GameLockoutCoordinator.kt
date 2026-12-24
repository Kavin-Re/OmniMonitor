package com.omnimonitor.app.feature.lockout

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.omnimonitor.app.MainActivity
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockRuleMemberEntity
import com.omnimonitor.app.telemetry.notifications.NotificationSnoozeRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var lastTickElapsedMs: Long = 0L

    @Volatile
    private var continuousSessionMs: Long = 0L

    @Volatile
    private var lastGameActiveElapsedMs: Long = 0L

    suspend fun ensureDefaultGamesPool(context: Context): LockRuleEntity {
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
        val db = AppDatabase.getInstance(context)
        val dao = db.lockDao()
        val enabledRules = dao.getEnabledRules()
        if (enabledRules.isEmpty()) {
            _liveBanner.value = null
            NotificationSnoozeRegistry.snoozedPackages = emptySet()
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val deltaMs = if (lastTickElapsedMs in 1 until nowElapsed) {
            (nowElapsed - lastTickElapsedMs).coerceAtMost(60_000L)
        } else 0L
        lastTickElapsedMs = nowElapsed

        val nowUtc = TrustedTimeClock.now(elapsedRealtimeMs = nowElapsed).trustedUtcMs
        val pmPower = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val isInteractive = pmPower?.isInteractive ?: true
        val isKeyguardLocked = km?.isKeyguardLocked ?: false
        val interruptionFilter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL

        val foregroundPkg = queryLatestForegroundPackage(context, nowUtc)
        val visiblePackages = if (foregroundPkg != null) setOf(foregroundPkg) else emptySet()
        val snoozedSet = mutableSetOf<String>()

        for (rule in enabledRules) {
            val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
            val members = dao.getMembersForRule(rule.ruleId).filter { !it.excluded }.map { it.packageName }.toSet()
            if (members.isEmpty()) continue

            val currentUsage = dao.getPoolUsage(rule.ruleId, cycleKey)
            val activeTimers = dao.getActiveTimers().filter { it.ruleId == rule.ruleId }
            val hasActivePass = activeTimers.any {
                (it.timerType == "PASS" || it.timerType == "BREAK_GLASS") && it.expiresAtUtc > nowUtc
            }
            if (hasActivePass) continue

            val cooldownActive = activeTimers.any { it.timerType == "COOLDOWN" && it.expiresAtUtc > nowUtc }
            val gapSinceActive = if (lastGameActiveElapsedMs > 0L) (nowElapsed - lastGameActiveElapsedMs) else 0L

            val tickResult = SessionEnforcementEngine.evaluateTick(
                SessionTickInput(
                    rule = rule,
                    poolUsage = currentUsage,
                    visiblePackages = visiblePackages,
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

            if (!tickResult.pauseCounting && deltaMs > 0L) {
                lastGameActiveElapsedMs = nowElapsed
                continuousSessionMs = if (tickResult.resetContinuousSession) 0L else continuousSessionMs + deltaMs
                val updated = LockPolicyEngine.addUnionPoolDelta(currentUsage, rule.ruleId, cycleKey, deltaMs, nowUtc)
                val withGraceFlag = if (tickResult.action == EnforcementAction.SAVE_GRACE_ACTIVE) {
                    updated.copy(saveGraceUsed = true)
                } else updated
                dao.upsertPoolUsage(withGraceFlag)
            } else if (tickResult.resetContinuousSession) {
                continuousSessionMs = 0L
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

            val isLocked = tickResult.action == EnforcementAction.LOCKED_BUDGET_EXHAUSTED ||
                tickResult.action == EnforcementAction.LOCKED_SESSION_COOLDOWN
            if (isLocked) {
                snoozedSet += members
                if (!drillModeEnabled && tickResult.triggeringPackage != null) {
                    enforceLockOnPackage(context, rule.ruleId, tickResult.triggeringPackage, nowUtc)
                }
            }
        }
        NotificationSnoozeRegistry.snoozedPackages = snoozedSet
    }

    private suspend fun enforceLockOnPackage(
        context: Context,
        ruleId: String,
        packageName: String,
        nowUtc: Long
    ) {
        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = ReinstallGuard.currentUserSerial(context)
        if (ShizukuShellExecutor.isShizukuAvailable()) {
            LockoutEnforcer.suspendPackageWithJournal(
                context = context,
                dao = dao,
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                bootId = "runtime",
                executor = ShizukuShellExecutor
            )
            LockoutEnforcer.forceStopAfterGrace(dao, ruleId, packageName, userSerial, "runtime", ShizukuShellExecutor)
        } else if (Settings.canDrawOverlays(context)) {
            // T1 fallback: redirect to OmniMonitor LockoutScreen
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("navigate_to", "lockout")
                putExtra("locked_package", packageName)
            }
            runCatching { context.startActivity(intent) }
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
                detail = if (ShizukuShellExecutor.isShizukuAvailable()) "T2_SUSPEND" else "T1_REDIRECT",
                metadataJson = null
            )
        )
    }

    suspend fun releaseAllLocks(context: Context): Int {
        val dao = AppDatabase.getInstance(context).lockDao()
        var released = 0
        for (susp in dao.getActiveSuspensions()) {
            if (ShizukuShellExecutor.isShizukuAvailable()) {
                if (LockoutEnforcer.unsuspendPackageWithJournal(dao, susp.packageName, susp.userSerial, "runtime", ShizukuShellExecutor)) {
                    released++
                }
            } else {
                dao.markSuspensionRestored(susp.packageName, susp.userSerial, System.currentTimeMillis())
                released++
            }
        }
        released += LockoutEnforcer.restoreAllPipJournals(dao, ShizukuShellExecutor)
        NotificationSnoozeRegistry.snoozedPackages = emptySet()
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

    private fun queryLatestForegroundPackage(context: Context, nowUtc: Long): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        return runCatching {
            val events = usm.queryEvents(nowUtc - 120_000L, nowUtc)
            val event = UsageEvents.Event()
            var latestPkg: String? = null
            var latestTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED && event.timeStamp >= latestTs) {
                    latestTs = event.timeStamp
                    latestPkg = event.packageName
                }
            }
            latestPkg
        }.getOrNull()
    }
}

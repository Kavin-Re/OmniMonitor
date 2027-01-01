package com.omnimonitor.app.feature.lockout

import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.security.MessageDigest

data class PackageIdentityKey(
    val userSerial: Int,
    val packageName: String,
    val signerSha256: String?
)

data class ReinstallDecision(
    val shouldRelock: Boolean,
    val matchingRuleIds: List<String>,
    val signerChanged: Boolean
)

object ReinstallGuard {
    fun currentUserSerial(context: Context): Int {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager ?: return 0
        return um.getSerialNumberForUser(Process.myUserHandle()).toInt()
    }

    /** What `--user` expects. The serial number is for storage: it differs once a user or work profile was deleted. */
    fun currentUserId(): Int = Process.myUid() / 100_000

    fun getSignerSha256(context: Context, packageName: String): String? {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
            val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.signatures?.firstOrNull()?.toByteArray()
            } ?: return null

            MessageDigest.getInstance("SHA-256")
                .digest(certBytes)
                .joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    suspend fun evaluateReinstall(
        dao: LockDao,
        identity: PackageIdentityKey,
        nowUtcMs: Long = System.currentTimeMillis(),
        extraBudgetByRuleMs: Map<String, Long> = emptyMap(),
        scheduledLocked: Boolean = false,
        lockNowRuleIds: Set<String> = emptySet(),
        cycleKeyProvider: suspend (ruleId: String) -> String
    ): ReinstallDecision {
        val members = dao.getMembersByPackage(identity.packageName, identity.userSerial)
            .filter { !it.excluded }
        if (members.isEmpty()) {
            return ReinstallDecision(shouldRelock = false, matchingRuleIds = emptyList(), signerChanged = false)
        }

        val activeTimers = dao.getActiveTimers().filter { it.expiresAtUtc > nowUtcMs }
        val matchingRuleIds = mutableListOf<String>()
        var signerChanged = false
        for (member in members) {
            if (member.signerSha256 != null && identity.signerSha256 != null && member.signerSha256 != identity.signerSha256) {
                signerChanged = true
            }
            val rule = dao.getRule(member.ruleId) ?: continue
            if (!rule.enabled) continue
            if (rule.ruleId in lockNowRuleIds) {
                matchingRuleIds += rule.ruleId
                continue
            }
            val ruleTimers = activeTimers.filter { it.ruleId == rule.ruleId }
            if (ruleTimers.any { it.timerType == "STUDY_SPRINT" }) {
                matchingRuleIds += rule.ruleId
                continue
            }
            val hasPass = ruleTimers.any { it.timerType == "PASS" || it.timerType == "BREAK_GLASS" }
            if (hasPass) continue
            val hasCooldown = ruleTimers.any { it.timerType == "COOLDOWN" }
            val cycleKey = cycleKeyProvider(rule.ruleId)
            val usage = UsageAccumulator.current(dao, rule.ruleId, cycleKey)
            val effectiveBudgetMs = (rule.dailyBudgetMs + (extraBudgetByRuleMs[rule.ruleId] ?: 0L)).coerceAtLeast(0L)
            if (scheduledLocked || hasCooldown ||
                // An update during the two minutes to save must not take them away.
                ((usage?.usedMs ?: 0L) >= effectiveBudgetMs && SaveGrace.leftMs(usage, usage?.usedMs ?: 0L, effectiveBudgetMs) <= 0L)
            ) {
                matchingRuleIds += rule.ruleId
            }
        }
        return ReinstallDecision(
            shouldRelock = matchingRuleIds.isNotEmpty(),
            matchingRuleIds = matchingRuleIds,
            signerChanged = signerChanged
        )
    }

    suspend fun handlePackageReinstalled(
        dao: LockDao,
        identity: PackageIdentityKey,
        bootId: String,
        nowUtcMs: Long = System.currentTimeMillis(),
        extraBudgetByRuleMs: Map<String, Long> = emptyMap(),
        scheduledLocked: Boolean = false,
        lockNowRuleIds: Set<String> = emptySet(),
        elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
        cycleKeyProvider: suspend (String) -> String
    ): ReinstallDecision {
        val decision = evaluateReinstall(
            dao = dao,
            identity = identity,
            nowUtcMs = nowUtcMs,
            extraBudgetByRuleMs = extraBudgetByRuleMs,
            scheduledLocked = scheduledLocked,
            lockNowRuleIds = lockNowRuleIds,
            cycleKeyProvider = cycleKeyProvider
        )
        if (decision.shouldRelock) {
            dao.insertLockEvent(
                LockEventEntity(
                    timestampUtc = System.currentTimeMillis(),
                    elapsedRealtimeMs = elapsedRealtimeProvider(),
                    bootId = bootId,
                    ruleId = decision.matchingRuleIds.firstOrNull(),
                    packageName = identity.packageName,
                    userSerial = identity.userSerial,
                    eventType = "REINSTALLED_WHILE_LOCKED",
                    detail = "Rules=${decision.matchingRuleIds.joinToString(",")}; signerChanged=${decision.signerChanged}",
                    metadataJson = null
                )
            )
        }
        return decision
    }

    /** Android numbers the changes from 0 again after each restart. Null means that nothing changed since. */
    fun getChangedPackagesSince(context: Context, lastSequenceNumber: Int): Pair<Int, List<String>> {
        val changed = context.packageManager.getChangedPackages(lastSequenceNumber)
            ?: return lastSequenceNumber to emptyList()
        return changed.sequenceNumber to changed.packageNames
    }

    /**
     * Suspends those of [packages] that are limited while their time is closed. Without the rights to suspend, the
     * next tick covers them when they are opened. Returns true when one of them is closed now.
     */
    suspend fun lockIfClosed(context: Context, packages: Collection<String>, bootId: String): Boolean {
        if (ParentModeManager.isActive(context) || GameLockoutCoordinator.drillModeEnabled) return false
        GameLockoutCoordinator.loadPersistedState(context) // After a restart no tick has read the schedules yet.
        val adultTarget = SharedAppSessionManager.getActiveAdultSession(context)?.targetKey
            ?.let(SharedAppSessionManager::canonicalTargetKey)
        val dao = AppDatabase.getInstance(context).lockDao()
        val userSerial = currentUserSerial(context)
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val allowances = dao.getEnabledRules().associate { it.ruleId to GrantsLedger.allowance(context, it, nowUtc) }
        val scheduledLocked = ScheduleAndBurstEngine.isWithinSchedule(GameLockoutCoordinator.sleepSchedule, nowUtc) ||
            ScheduleAndBurstEngine.isWithinSchedule(GameLockoutCoordinator.studySchedule, nowUtc)
        var anyClosed = false
        for (pkg in packages) {
            if (adultTarget != null && SharedAppSessionManager.canonicalTargetKey(pkg) == adultTarget) continue
            if (GameLockoutCoordinator.isCountOnlyTarget(context, pkg)) continue
            // Shared apps keep their question, which also lets a parent in. The tick decides about them.
            if (SharedAppSessionManager.isSharedTarget(pkg) && SharedAppSessionManager.isSharedModeActive(context)) continue
            val decision = handlePackageReinstalled(
                dao = dao,
                identity = PackageIdentityKey(userSerial, pkg, getSignerSha256(context, pkg)),
                bootId = bootId,
                nowUtcMs = nowUtc,
                extraBudgetByRuleMs = allowances.mapValues { (ruleId, allowance) ->
                    allowance.effectiveBudgetMs - (dao.getRule(ruleId)?.dailyBudgetMs ?: 0L)
                },
                scheduledLocked = scheduledLocked,
                lockNowRuleIds = allowances.filterValues { it.lockNow }.keys
            ) { ruleId ->
                val rule = dao.getRule(ruleId)
                LockPolicyEngine.computeCycleKey(nowUtc, rule?.zoneId ?: GuardZone.id(context), rule?.resetHour ?: 4)
            }
            if (!decision.shouldRelock) continue
            anyClosed = true
            val ruleId = decision.matchingRuleIds.first()
            if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
                LockoutEnforcer.suspendAsDeviceOwnerWithJournal(context, dao, ruleId, pkg, userSerial, nowUtc)
            } else if (PrivilegedShellExecutor.isAvailable()) {
                LockoutEnforcer.suspendPackageWithJournal(context, dao, ruleId, pkg, userSerial, bootId, PrivilegedShellExecutor)
            }
        }
        return anyClosed
    }
}

class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
        val pkg = intent.data?.schemeSpecificPart ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                onPackageChanged(context, pkg)
            } finally {
                pending?.finish()
            }
        }
    }

    internal suspend fun onPackageChanged(context: Context, pkg: String) {
        UrlBarGamingWatcher.refreshBrowsers(context)
        // Also during Parent Mode: a game that a parent installs is limited once it ends.
        val added = NewAppEnroller.enroll(context, listOf(pkg))
        val closed = ReinstallGuard.lockIfClosed(context, listOf(pkg), bootId = "runtime")
        if (added.isNotEmpty() || closed) GameLockoutCoordinator.tickEnforcement(context)
    }
}

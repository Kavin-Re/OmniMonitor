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

    fun getChangedPackagesSince(context: Context, lastSequenceNumber: Int): Pair<Int, List<String>> {
        val changed = context.packageManager.getChangedPackages(lastSequenceNumber)
            ?: return 0 to emptyList()
        return changed.sequenceNumber to changed.packageNames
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
                UrlBarGamingWatcher.refreshBrowsers(context)
                if (ParentModeManager.isActive(context)) return@launch
                val adultTarget = SharedAppSessionManager.getActiveAdultSession(context)?.targetKey
                if (adultTarget != null &&
                    SharedAppSessionManager.canonicalTargetKey(adultTarget) == SharedAppSessionManager.canonicalTargetKey(pkg)
                ) {
                    return@launch
                }
                val db = AppDatabase.getInstance(context)
                val dao = db.lockDao()
                val userSerial = ReinstallGuard.currentUserSerial(context)
                val signer = ReinstallGuard.getSignerSha256(context, pkg)
                val identity = PackageIdentityKey(userSerial, pkg, signer)
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val extraBudgetByRuleMs = mutableMapOf<String, Long>()
                val lockNowRuleIds = mutableSetOf<String>()
                for (member in dao.getMembersByPackage(pkg, userSerial)) {
                    val rule = dao.getRule(member.ruleId) ?: continue
                    val allowance = GrantsLedger.allowance(context, rule, nowUtc)
                    extraBudgetByRuleMs[rule.ruleId] = allowance.effectiveBudgetMs - rule.dailyBudgetMs
                    if (allowance.lockNow) lockNowRuleIds += rule.ruleId
                }
                val scheduleLocked = ScheduleAndBurstEngine.isWithinSchedule(GameLockoutCoordinator.sleepSchedule, nowUtc) ||
                    ScheduleAndBurstEngine.isWithinSchedule(GameLockoutCoordinator.studySchedule, nowUtc)
                val decision = ReinstallGuard.handlePackageReinstalled(
                    dao = dao,
                    identity = identity,
                    bootId = "runtime",
                    nowUtcMs = nowUtc,
                    extraBudgetByRuleMs = extraBudgetByRuleMs,
                    scheduledLocked = scheduleLocked,
                    lockNowRuleIds = lockNowRuleIds
                ) { ruleId ->
                    val rule = dao.getRule(ruleId)
                    LockPolicyEngine.computeCycleKey(
                        nowUtc,
                        rule?.zoneId ?: java.time.ZoneId.systemDefault().id,
                        rule?.resetHour ?: 4
                    )
                }
                if (decision.shouldRelock) {
                    if (DeviceOwnerEnforcer.isDeviceOwner(context)) {
                        LockoutEnforcer.suspendAsDeviceOwnerWithJournal(
                            context, dao, decision.matchingRuleIds.first(), pkg, userSerial, nowUtc
                        )
                    } else if (PrivilegedShellExecutor.isAvailable()) {
                        LockoutEnforcer.suspendPackageWithJournal(
                            context = context,
                            dao = dao,
                            ruleId = decision.matchingRuleIds.first(),
                            packageName = pkg,
                            userSerial = userSerial,
                            bootId = "runtime",
                            executor = PrivilegedShellExecutor
                        )
                    }
                    GameLockoutCoordinator.tickEnforcement(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

package com.omnimonitor.app.feature.lockout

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
        cycleKeyProvider: suspend (ruleId: String) -> String
    ): ReinstallDecision {
        val members = dao.getMembersByPackage(identity.packageName, identity.userSerial)
            .filter { !it.excluded }
        if (members.isEmpty()) {
            return ReinstallDecision(shouldRelock = false, matchingRuleIds = emptyList(), signerChanged = false)
        }

        val matchingRuleIds = mutableListOf<String>()
        var signerChanged = false
        for (member in members) {
            if (member.signerSha256 != null && identity.signerSha256 != null && member.signerSha256 != identity.signerSha256) {
                signerChanged = true
            }
            val rule = dao.getRule(member.ruleId) ?: continue
            if (!rule.enabled) continue
            val cycleKey = cycleKeyProvider(rule.ruleId)
            val usage = dao.getPoolUsage(rule.ruleId, cycleKey)
            if ((usage?.usedMs ?: 0L) >= rule.dailyBudgetMs) {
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
        elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
        cycleKeyProvider: suspend (String) -> String
    ): ReinstallDecision {
        val decision = evaluateReinstall(dao, identity, cycleKeyProvider)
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
            ?: return lastSequenceNumber to emptyList()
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
                val db = AppDatabase.getInstance(context)
                val dao = db.lockDao()
                val userSerial = ReinstallGuard.currentUserSerial(context)
                val signer = ReinstallGuard.getSignerSha256(context, pkg)
                val identity = PackageIdentityKey(userSerial, pkg, signer)
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val decision = ReinstallGuard.handlePackageReinstalled(dao, identity, "runtime") { ruleId ->
                    val rule = dao.getRule(ruleId)
                    LockPolicyEngine.computeCycleKey(
                        nowUtc,
                        rule?.zoneId ?: java.time.ZoneId.systemDefault().id,
                        rule?.resetHour ?: 4
                    )
                }
                if (decision.shouldRelock && ShizukuShellExecutor.isShizukuAvailable()) {
                    LockoutEnforcer.suspendPackageWithJournal(
                        context = context,
                        dao = dao,
                        ruleId = decision.matchingRuleIds.first(),
                        packageName = pkg,
                        userSerial = userSerial,
                        bootId = "runtime",
                        executor = ShizukuShellExecutor
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }
}

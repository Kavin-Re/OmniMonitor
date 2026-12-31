package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockSuspensionEntity
import com.omnimonitor.app.core.database.entity.PipAppOpJournalEntity
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor

object LockoutEnforcer {
    private val SAFE_PKG = Regex("^[a-zA-Z0-9_.]{1,128}$")

    private fun isSafeTarget(packageName: String, userId: Int): Boolean =
        userId >= 0 && SAFE_PKG.matches(packageName)

    fun executeSuspendCommand(packageName: String, userId: Int, executor: ShellCommandExecutor): Pair<Int, String> {
        if (!isSafeTarget(packageName, userId)) return -1 to "INVALID_PACKAGE_OR_USER"
        val primary = executor.run("cmd package suspend --user $userId $packageName")
        return if (primary.first == 0) primary else executor.run("pm suspend --user $userId $packageName")
    }

    fun executeUnsuspendCommand(packageName: String, userId: Int, executor: ShellCommandExecutor): Pair<Int, String> {
        if (!isSafeTarget(packageName, userId)) return -1 to "INVALID_PACKAGE_OR_USER"
        val primary = executor.run("cmd package unsuspend --user $userId $packageName")
        return if (primary.first == 0) primary else executor.run("pm unsuspend --user $userId $packageName")
    }

    suspend fun suspendPackageWithJournal(
        context: Context,
        dao: LockDao,
        ruleId: String,
        packageName: String,
        userSerial: Int,
        bootId: String,
        executor: ShellCommandExecutor
    ): Boolean {
        if (ProtectedPackageGuard.checkPackage(context, packageName).isProtected) {
            return false
        }
        val nowUtc = System.currentTimeMillis()
        val priorSuspended = runCatching {
            val flags = context.packageManager.getApplicationInfo(packageName, 0).flags
            (flags and ApplicationInfo.FLAG_SUSPENDED) != 0
        }.getOrDefault(false)

        val (exit, output) = executeSuspendCommand(packageName, ReinstallGuard.currentUserId(), executor)
        val verifiedSuspended = if (exit == 0) {
            runCatching {
                val flags = context.packageManager.getApplicationInfo(packageName, 0).flags
                (flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            }.getOrDefault(true)
        } else {
            false
        }

        // An active row describes a suspension that is still in place. Keep it: a later attempt would record
        // our own suspension as the prior state, or replace the row with FAILED and forget to undo it.
        val alreadyJournaled = dao.getActiveSuspensions()
            .any { it.packageName == packageName && it.userSerial == userSerial }
        if (!alreadyJournaled) {
            dao.upsertSuspension(
                LockSuspensionEntity(
                    packageName = packageName,
                    userSerial = userSerial,
                    ruleId = ruleId,
                    suspendedAtUtc = nowUtc,
                    priorFlagSuspended = priorSuspended,
                    restoredAtUtc = null,
                    status = if (verifiedSuspended) "SUSPENDED" else "FAILED"
                )
            )
        }
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtc,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = bootId,
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                eventType = if (verifiedSuspended) "PM_SUSPENDED" else "PM_SUSPEND_FAILED",
                detail = output.take(200),
                metadataJson = null
            )
        )
        return verifiedSuspended
    }

    /** Suspends through Device Owner and journals it, so the reconciler can release it later. */
    suspend fun suspendAsDeviceOwnerWithJournal(
        context: Context,
        dao: LockDao,
        ruleId: String,
        packageName: String,
        userSerial: Int,
        nowUtc: Long
    ): Boolean {
        val failed = DeviceOwnerEnforcer.suspendPackagesNative(context, listOf(packageName), true)
        // Protected packages are skipped by the enforcer, so an empty failure list alone does not mean "suspended".
        if (failed.isNotEmpty() || ProtectedPackageGuard.checkPackage(context, packageName).isProtected) return false
        val alreadyJournaled = dao.getActiveSuspensions()
            .any { it.packageName == packageName && it.userSerial == userSerial }
        if (!alreadyJournaled) {
            dao.upsertSuspension(
                LockSuspensionEntity(
                    packageName = packageName,
                    userSerial = userSerial,
                    ruleId = ruleId,
                    suspendedAtUtc = nowUtc,
                    priorFlagSuspended = false,
                    restoredAtUtc = null,
                    status = "SUSPENDED"
                )
            )
        }
        return true
    }

    suspend fun unsuspendPackageWithJournal(
        dao: LockDao,
        packageName: String,
        userSerial: Int,
        bootId: String,
        executor: ShellCommandExecutor
    ): Boolean {
        val nowUtc = System.currentTimeMillis()
        val (exit, output) = executeUnsuspendCommand(packageName, ReinstallGuard.currentUserId(), executor)
        if (exit == 0) {
            dao.markSuspensionRestored(packageName, userSerial, nowUtc)
        }
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtc,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = bootId,
                ruleId = null,
                packageName = packageName,
                userSerial = userSerial,
                eventType = if (exit == 0) "PM_UNSUSPENDED" else "PM_UNSUSPEND_FAILED",
                detail = output.take(200),
                metadataJson = null
            )
        )
        return exit == 0
    }

    suspend fun forceStopAfterGrace(
        dao: LockDao,
        ruleId: String,
        packageName: String,
        userSerial: Int,
        bootId: String,
        executor: ShellCommandExecutor
    ): Boolean {
        val userId = ReinstallGuard.currentUserId()
        if (!isSafeTarget(packageName, userId)) return false
        val nowUtc = System.currentTimeMillis()
        val (exit, output) = executor.run("am force-stop --user $userId $packageName")
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtc,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = bootId,
                ruleId = ruleId,
                packageName = packageName,
                userSerial = userSerial,
                eventType = if (exit == 0) "FORCE_STOPPED" else "FORCE_STOP_FAILED",
                detail = output.take(200),
                metadataJson = null
            )
        )
        return exit == 0
    }

    suspend fun ignorePipWithJournal(
        dao: LockDao,
        packageName: String,
        uid: Int,
        priorMode: Int,
        executor: ShellCommandExecutor
    ): Boolean {
        if (uid < 0 || !SAFE_PKG.matches(packageName)) return false
        val nowUtc = System.currentTimeMillis()
        // On a repeated lock the current mode is already our own IGNORE, so the first journaled mode wins.
        val alreadyJournaled = dao.getActivePipJournals().any { it.packageName == packageName && it.uid == uid }
        if (!alreadyJournaled) {
            dao.upsertPipJournal(
                PipAppOpJournalEntity(
                    packageName = packageName,
                    uid = uid,
                    priorMode = priorMode,
                    changedAtUtc = nowUtc,
                    restoredAtUtc = null,
                    active = true
                )
            )
        }
        val (exit, _) = executor.run("cmd appops set --uid $uid PICTURE_IN_PICTURE ignore")
        return exit == 0
    }

    suspend fun restoreAllPipJournals(
        dao: LockDao,
        executor: ShellCommandExecutor
    ): Int = restorePipJournals(dao, executor) { true }

    suspend fun restorePipJournals(
        dao: LockDao,
        executor: ShellCommandExecutor,
        shouldRestore: (String) -> Boolean
    ): Int {
        var restored = 0
        val nowUtc = System.currentTimeMillis()
        for (entry in dao.getActivePipJournals().filter { shouldRestore(it.packageName) }) {
            val modeStr = when (entry.priorMode) {
                0 -> "allow"
                1 -> "ignore"
                2 -> "deny"
                else -> "default"
            }
            val (exit, _) = executor.run("cmd appops set --uid ${entry.uid} PICTURE_IN_PICTURE $modeStr")
            if (exit == 0) {
                dao.markPipRestored(entry.packageName, entry.uid, nowUtc)
                restored++
            }
        }
        return restored
    }
}

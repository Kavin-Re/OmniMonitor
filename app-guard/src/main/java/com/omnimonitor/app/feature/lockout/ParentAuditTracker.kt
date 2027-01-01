package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import java.text.DateFormat
import java.util.Date

/**
 * Tracks parent-only sessions, extra-time grants, and suspicious PIN usage triggers
 * (failed attempts beforehand, Night Quiet hours, or continuous/rapid-repeat PIN unlocks).
 * Biometrics are excluded from unlock methods on shared devices.
 */
object ParentAuditTracker {

    private const val PREFS_NAME = "omnimonitor_parent_audit"
    private const val KEY_DISMISSED_SUSPICIOUS_UTC = "dismissed_suspicious_utc"

    private const val FAILURE_LOOKBACK_MS = 15L * 60_000L
    private const val CONTINUOUS_LOOKBACK_MS = 60L * 60_000L
    private const val MIN_FAILURES_BEFOREHAND = 2
    private const val MIN_CONTINUOUS_PIN_ACTIONS = 2

    private val lock = Any()
    private var parentModeStartUtcMs: Long = 0L
    private var parentModeStartMethod: String = "PIN"
    private val parentModeApps = linkedSetOf<String>()

    private val AUDIT_EVENT_TYPES = setOf(
        "EXTRA_TIME_ADDED",
        "PARENT_MODE_STARTED",
        "PARENT_MODE_ENDED",
        "ADULT_SESSION_STARTED",
        "ADULT_SESSION_ENDED",
        "OWNER_SESSION_OPENED",
        "PIN_ATTEMPT_FAILED",
        "SUSPICIOUS_PIN_ACTIVITY",
        "PARENT_COMMAND_APPLIED"
    )

    data class AuditRow(
        val id: Long,
        val timestampUtc: Long,
        val timeLabel: String,
        val title: String,
        val detail: String,
        val isAlert: Boolean
    )

    fun onParentModeStarted(method: String, nowUtcMs: Long) {
        synchronized(lock) {
            parentModeStartUtcMs = nowUtcMs
            parentModeStartMethod = normalizeMethod(method)
            parentModeApps.clear()
        }
    }

    fun recordParentModeForegroundApp(context: Context, packageName: String?) {
        if (packageName.isNullOrBlank() ||
            packageName == context.packageName ||
            SharedAppSessionManager.isTransientSystemOrIme(packageName, context.packageName)
        ) {
            return
        }
        synchronized(lock) {
            if (parentModeStartUtcMs > 0L && parentModeApps.size < 12) {
                parentModeApps += packageName
            }
        }
    }

    suspend fun onParentModeEnded(context: Context, dao: LockDao, nowUtcMs: Long) {
        val (startedUtc, method, apps) = synchronized(lock) {
            val s = parentModeStartUtcMs
            val m = parentModeStartMethod
            val a = parentModeApps.toList()
            parentModeStartUtcMs = 0L
            parentModeApps.clear()
            Triple(s, m, a)
        }
        if (startedUtc <= 0L) return
        val durationMin = ((nowUtcMs - startedUtc).coerceAtLeast(0L) / 60_000L).coerceAtLeast(1L)
        val appNames = if (apps.isEmpty()) {
            "none recorded"
        } else {
            apps.take(4).joinToString(", ") { GameLockoutCoordinator.getHumanAppLabel(context, it) }
        }
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtcMs,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = null,
                packageName = apps.firstOrNull(),
                userSerial = null,
                eventType = "PARENT_MODE_ENDED",
                detail = "Parent Mode lasted ${durationMin}m ($method) · Apps: $appNames",
                metadataJson = null
            )
        )
    }

    suspend fun recordPinFailure(
        dao: LockDao,
        nowUtcMs: Long,
        detail: String = "Wrong PIN entered"
    ) {
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtcMs,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = null,
                packageName = null,
                userSerial = null,
                eventType = "PIN_ATTEMPT_FAILED",
                detail = detail.take(200),
                metadataJson = null
            )
        )
    }

    suspend fun evaluateSuspiciousPinTriggers(
        context: Context,
        dao: LockDao,
        actionLabel: String,
        unlockMethod: String,
        nowUtcMs: Long
    ) {
        val normalized = normalizeMethod(unlockMethod)
        if (normalized != "PIN") return

        val recent = dao.getLockEventsBetween(nowUtcMs - CONTINUOUS_LOOKBACK_MS, nowUtcMs + 1_000L)
        val reasons = mutableListOf<String>()

        val failedBeforehand = recent.count {
            it.eventType == "PIN_ATTEMPT_FAILED" && it.timestampUtc >= nowUtcMs - FAILURE_LOOKBACK_MS
        }
        if (failedBeforehand >= MIN_FAILURES_BEFOREHAND) {
            reasons += "$failedBeforehand wrong PIN tries beforehand"
        }

        val nightQuietActive = ScheduleAndBurstEngine.isWithinSchedule(
            GameLockoutCoordinator.sleepSchedule,
            nowUtcMs
        )
        if (nightQuietActive) {
            reasons += "during Night Quiet"
        }

        val recentPinActions = recent.count {
            (it.eventType == "EXTRA_TIME_ADDED" ||
                it.eventType == "PARENT_MODE_STARTED" ||
                it.eventType == "OWNER_SESSION_OPENED") &&
                it.detail.contains("PIN", ignoreCase = true)
        }
        if (recentPinActions >= MIN_CONTINUOUS_PIN_ACTIONS) {
            reasons += "continuous PIN unlocks ($recentPinActions in 60m)"
        }

        if (reasons.isNotEmpty()) {
            dao.insertLockEvent(
                LockEventEntity(
                    timestampUtc = nowUtcMs,
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                    bootId = "runtime",
                    ruleId = null,
                    packageName = null,
                    userSerial = null,
                    eventType = "SUSPICIOUS_PIN_ACTIVITY",
                    detail = "$actionLabel · ${reasons.joinToString(", ")}".take(200),
                    metadataJson = null
                )
            )
        }
    }

    fun normalizeMethod(raw: String): String {
        val lower = raw.lowercase()
        return when {
            "recovery" in lower -> "Recovery"
            "totp" in lower || "authenticator" in lower -> "TOTP"
            else -> "PIN"
        }
    }

    fun latestSuspiciousAlert(context: Context, events: List<LockEventEntity>): LockEventEntity? {
        val dismissedUtc = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_DISMISSED_SUSPICIOUS_UTC, 0L)
        return events.firstOrNull {
            it.eventType == "SUSPICIOUS_PIN_ACTIVITY" && it.timestampUtc > dismissedUtc
        }
    }

    fun dismissSuspiciousAlert(context: Context, latestUtc: Long) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_DISMISSED_SUSPICIOUS_UTC, latestUtc)
            .apply()
    }

    fun auditRows(context: Context, events: List<LockEventEntity>, limit: Int = 12): List<AuditRow> {
        val timeFmt = DateFormat.getTimeInstance(DateFormat.SHORT)
        return events
            .asSequence()
            .filter { it.eventType in AUDIT_EVENT_TYPES }
            .take(limit)
            .map { event ->
                val title = when (event.eventType) {
                    "EXTRA_TIME_ADDED" -> "Extra time granted"
                    "PARENT_MODE_STARTED" -> "Parent Mode started"
                    "PARENT_MODE_ENDED" -> "Parent Mode ended"
                    "ADULT_SESSION_STARTED" -> "This App Only started"
                    "ADULT_SESSION_ENDED" -> "This App Only ended"
                    "OWNER_SESSION_OPENED" -> "Console unlocked"
                    "PIN_ATTEMPT_FAILED" -> "Wrong PIN entered"
                    "SUSPICIOUS_PIN_ACTIVITY" -> "Suspicious PIN activity"
                    "PARENT_COMMAND_APPLIED" -> "Remote parent command"
                    else -> event.eventType
                }
                AuditRow(
                    id = event.id,
                    timestampUtc = event.timestampUtc,
                    timeLabel = timeFmt.format(Date(event.timestampUtc)),
                    title = title,
                    detail = event.detail.ifBlank { event.packageName.orEmpty() },
                    isAlert = event.eventType == "SUSPICIOUS_PIN_ACTIVITY" || event.eventType == "PIN_ATTEMPT_FAILED"
                )
            }
            .toList()
    }
}

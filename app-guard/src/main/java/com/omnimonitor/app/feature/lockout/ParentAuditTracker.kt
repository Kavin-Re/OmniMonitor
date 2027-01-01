package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** What was typed to prove that a parent is here. A fingerprint is none of these, so it never counts as a PIN. */
enum class UnlockMethod(val label: String) { PIN("PIN"), TOTP("TOTP"), RECOVERY("Recovery") }

/** One accepted code. Everything given with it belongs to this one unlock. */
data class ParentUnlock(val method: UnlockMethod, val atUtcMs: Long)

/**
 * Writes down what parents open and give, and flags unusual use of the PIN.
 *
 * Only the PIN can look suspicious: a child may have seen it, while an authenticator or recovery code is not guessed.
 * Study Hours are no reason, only Night Quiet, wrong tries before the PIN, and several PIN unlocks within an hour.
 */
object ParentAuditTracker {
    private const val PREFS_NAME = "omnimonitor_parent_audit"
    private const val KEY_DISMISSED_SUSPICIOUS_UTC = "dismissed_suspicious_utc"
    private const val KEY_PENDING_ENDS = "pending_ends"
    private const val KEY_MODE_START_UTC = "mode_start_utc"
    private const val KEY_MODE_START_ELAPSED = "mode_start_elapsed"
    private const val KEY_MODE_SEEN_ELAPSED = "mode_seen_elapsed"
    private const val KEY_MODE_METHOD = "mode_method"
    private const val KEY_MODE_APPS = "mode_apps"

    private const val FAILURE_LOOKBACK_MS = 15L * 60_000L
    private const val CONTINUOUS_LOOKBACK_MS = 60L * 60_000L
    private const val MIN_FAILURES_BEFOREHAND = 2
    private const val MIN_CONTINUOUS_PIN_UNLOCKS = 2
    private const val SEEN_STEP_MS = 60_000L
    private const val MAX_APPS = 12

    const val SUSPICIOUS = "SUSPICIOUS_PIN_ACTIVITY"
    const val PARENT_UNLOCK = "PARENT_UNLOCK"
    const val PIN_FAILED = "PIN_ATTEMPT_FAILED"
    const val EXTRA_TIME = "EXTRA_TIME_ADDED"
    const val QUICK_PASS = "QUICK_PASS_STARTED"
    const val MODE_STARTED = "PARENT_MODE_STARTED"
    const val MODE_ENDED = "PARENT_MODE_ENDED"
    const val APP_ONLY_STARTED = "ADULT_SESSION_STARTED"
    const val APP_ONLY_ENDED = "ADULT_SESSION_ENDED"

    /** Shown in the console. [PARENT_UNLOCK] is left out: what was opened with it has its own row. */
    val AUDIT_EVENT_TYPES = listOf(
        EXTRA_TIME, QUICK_PASS, MODE_STARTED, MODE_ENDED, APP_ONLY_STARTED, APP_ONLY_ENDED,
        "OWNER_SESSION_OPENED", PIN_FAILED, SUSPICIOUS, "PARENT_COMMAND_APPLIED"
    )

    private val flushing = Mutex()

    data class AuditRow(
        val id: Long,
        val timestampUtc: Long,
        val timeLabel: String,
        val title: String,
        val detail: String,
        val isAlert: Boolean
    )

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- Codes and grants

    /** [isReview]: the PIN was typed only to look at the alert. That must not raise the next one. */
    suspend fun onCodeAccepted(context: Context, dao: LockDao, unlock: ParentUnlock, action: String, isReview: Boolean) {
        insert(
            dao, PARENT_UNLOCK, unlock.method.label, unlock.atUtcMs,
            metadata = if (isReview) JSONObject().put("review", true).toString() else null
        )
        if (!isReview) flagIfSuspicious(context, dao, action, unlock, unlock.atUtcMs)
    }

    suspend fun onWrongCode(dao: LockDao, nowUtcMs: Long) = insert(dao, PIN_FAILED, "", nowUtcMs)

    /** [unlock] is null for a fingerprint and on a phone without a PIN. Then the row names no method. */
    suspend fun onGranted(
        context: Context, dao: LockDao, eventType: String, what: String, action: String, unlock: ParentUnlock?, nowUtcMs: Long,
        packageName: String? = null
    ) {
        insert(dao, eventType, listOfNotNull(what.ifBlank { null }, unlock?.method?.label).joinToString(" · "), nowUtcMs, packageName)
        if (unlock != null) flagIfSuspicious(context, dao, action, unlock, nowUtcMs)
    }

    /** One unlock raises one alert at most. What is given with it later is added to the same alert. */
    private suspend fun flagIfSuspicious(context: Context, dao: LockDao, action: String, unlock: ParentUnlock, nowUtcMs: Long) {
        if (unlock.method != UnlockMethod.PIN) return
        val dismissedUtc = prefs(context).getLong(KEY_DISMISSED_SUSPICIOUS_UTC, 0L)
        val recent = dao.getLockEventsBetween(unlock.atUtcMs - CONTINUOUS_LOOKBACK_MS, nowUtcMs + 1_000L)
        val key = JSONObject().put("unlockUtc", unlock.atUtcMs).toString()

        recent.firstOrNull { it.eventType == SUSPICIOUS && it.metadataJson == key }?.let { alert ->
            val actions = alert.detail.substringBefore(" · ")
            if (alert.timestampUtc > dismissedUtc && action !in actions.split(", ")) {
                dao.updateLockEventDetail(alert.id, "$actions, $action · ${alert.detail.substringAfter(" · ")}".take(200))
            }
            return
        }

        // What led to an alert that a parent has dismissed is not held against the next unlock.
        val open = recent.filter { it.timestampUtc > dismissedUtc }
        val failures = open.count {
            it.eventType == PIN_FAILED && it.timestampUtc in (unlock.atUtcMs - FAILURE_LOOKBACK_MS)..unlock.atUtcMs
        }
        // One row per code that was typed, so what is given in the same visit never counts again.
        val unlocks = open.count {
            it.eventType == PARENT_UNLOCK && it.detail == UnlockMethod.PIN.label && it.metadataJson == null &&
                it.timestampUtc <= unlock.atUtcMs
        }
        val reasons = listOfNotNull(
            "$failures wrong PIN tries beforehand".takeIf { failures >= MIN_FAILURES_BEFOREHAND },
            "during Night Quiet".takeIf { ScheduleAndBurstEngine.isWithinSchedule(GameLockoutCoordinator.sleepSchedule, nowUtcMs) },
            "$unlocks PIN unlocks within an hour".takeIf { unlocks >= MIN_CONTINUOUS_PIN_UNLOCKS }
        )
        if (reasons.isNotEmpty()) insert(dao, SUSPICIOUS, "$action · ${reasons.joinToString(", ")}", nowUtcMs, metadata = key)
    }

    // ---- Parent Mode. Kept in a file, because the app may be stopped and the phone may sleep before the next tick.

    /** A second start while the mode is on belongs to the same use, so the first start stays. */
    @Synchronized
    fun onParentModeStarted(context: Context, unlock: ParentUnlock?, nowUtcMs: Long, nowElapsedMs: Long) {
        if (prefs(context).contains(KEY_MODE_START_UTC)) return
        prefs(context).edit()
            .putLong(KEY_MODE_START_UTC, nowUtcMs)
            .putLong(KEY_MODE_START_ELAPSED, nowElapsedMs)
            .putLong(KEY_MODE_SEEN_ELAPSED, nowElapsedMs)
            .putString(KEY_MODE_METHOD, unlock?.method?.label)
            .remove(KEY_MODE_APPS)
            .commit()
    }

    /** The mode was on at this moment. When the app is stopped, this is the last thing that is known about it. */
    @Synchronized
    fun onParentModeSeen(context: Context, nowElapsedMs: Long) {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_MODE_START_UTC)) return
        if (nowElapsedMs - prefs.getLong(KEY_MODE_SEEN_ELAPSED, 0L) >= SEEN_STEP_MS) {
            prefs.edit().putLong(KEY_MODE_SEEN_ELAPSED, nowElapsedMs).apply()
        }
    }

    fun parentModeSeenElapsedMs(context: Context): Long? =
        prefs(context).getLong(KEY_MODE_SEEN_ELAPSED, -1L).takeIf { it >= 0L }

    @Synchronized
    fun recordParentModeForegroundApp(context: Context, packageName: String?) {
        if (packageName.isNullOrBlank() || SharedAppSessionManager.isTransientSystemOrIme(packageName, context.packageName)) return
        val prefs = prefs(context)
        if (!prefs.contains(KEY_MODE_START_UTC)) return
        val apps = prefs.getString(KEY_MODE_APPS, null)?.split('\n').orEmpty()
        if (packageName in apps || apps.size >= MAX_APPS || packageName in ParentModeManager.resolveHomePackage(context)) return
        prefs.edit().putString(KEY_MODE_APPS, (apps + packageName).joinToString("\n")).apply()
    }

    /** Saved at once with the real end. [flush] writes the row, which may be hours later when the phone slept. */
    @Synchronized
    fun onParentModeEnded(context: Context, endedAtElapsedMs: Long) {
        val prefs = prefs(context)
        val startUtc = prefs.getLong(KEY_MODE_START_UTC, -1L).takeIf { it >= 0L } ?: return
        val lastedMs = (endedAtElapsedMs - prefs.getLong(KEY_MODE_START_ELAPSED, 0L)).coerceAtLeast(0L)
        val ended = JSONObject()
            .put("type", MODE_ENDED).put("utc", startUtc + lastedMs).put("lastedMs", lastedMs)
            .put("method", prefs.getString(KEY_MODE_METHOD, null) ?: "")
            .put("apps", prefs.getString(KEY_MODE_APPS, null) ?: "")
        prefs.edit()
            .remove(KEY_MODE_START_UTC).remove(KEY_MODE_START_ELAPSED).remove(KEY_MODE_SEEN_ELAPSED)
            .remove(KEY_MODE_METHOD).remove(KEY_MODE_APPS)
            .putString(KEY_PENDING_ENDS, pending(context).put(ended).toString())
            .commit()
    }

    @Synchronized
    fun onAppOnlyEnded(context: Context, target: String, endedAtUtcMs: Long, lastedMs: Long) {
        val ended = JSONObject().put("type", APP_ONLY_ENDED).put("utc", endedAtUtcMs).put("lastedMs", lastedMs).put("apps", target)
        prefs(context).edit().putString(KEY_PENDING_ENDS, pending(context).put(ended).toString()).commit()
    }

    private fun pending(context: Context): JSONArray =
        runCatching { JSONArray(prefs(context).getString(KEY_PENDING_ENDS, null) ?: "[]") }.getOrDefault(JSONArray())

    @Synchronized
    private fun takePending(context: Context): JSONArray = pending(context).also {
        if (it.length() > 0) prefs(context).edit().remove(KEY_PENDING_ENDS).commit()
    }

    /** Writes the rows of everything that has ended. Cheap when there is nothing. */
    suspend fun flush(context: Context, dao: LockDao = AppDatabase.getInstance(context).lockDao()) = flushing.withLock {
        val ends = takePending(context)
        for (i in 0 until ends.length()) {
            val end = ends.getJSONObject(i)
            val apps = end.optString("apps").split('\n').filter { it.isNotBlank() }
            val names = apps.take(4).joinToString(", ") { GameLockoutCoordinator.getHumanAppLabel(context, it) }
            val lasted = "${((end.getLong("lastedMs") + 30_000L) / 60_000L).coerceAtLeast(1L)}m"
            val detail = if (end.getString("type") == APP_ONLY_ENDED) {
                "$names · $lasted"
            } else {
                listOf("Lasted $lasted", end.optString("method"), if (names.isEmpty()) "" else "Apps: $names")
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            }
            insert(dao, end.getString("type"), detail, end.getLong("utc"), apps.firstOrNull())
        }
    }

    // ---- The console

    fun visibleAlert(context: Context, latest: LockEventEntity?): LockEventEntity? =
        latest?.takeIf { it.timestampUtc > prefs(context).getLong(KEY_DISMISSED_SUSPICIOUS_UTC, 0L) }

    fun dismissSuspiciousAlert(context: Context, latestUtc: Long) {
        prefs(context).edit().putLong(KEY_DISMISSED_SUSPICIOUS_UTC, latestUtc).apply()
    }

    fun auditRows(events: List<LockEventEntity>): List<AuditRow> {
        val timeFmt = DateFormat.getTimeInstance(DateFormat.SHORT)
        return events.map { event ->
            val title = when (event.eventType) {
                EXTRA_TIME -> "Extra time granted"
                QUICK_PASS -> "Quick Pass started"
                MODE_STARTED -> "Parent Mode started"
                MODE_ENDED -> "Parent Mode ended"
                APP_ONLY_STARTED -> "This App Only started"
                APP_ONLY_ENDED -> "This App Only ended"
                "OWNER_SESSION_OPENED" -> "Console unlocked"
                PIN_FAILED -> "Wrong PIN or code entered"
                SUSPICIOUS -> "Suspicious PIN activity"
                "PARENT_COMMAND_APPLIED" -> "Remote parent command"
                else -> event.eventType
            }
            AuditRow(
                id = event.id,
                timestampUtc = event.timestampUtc,
                timeLabel = timeFmt.format(Date(event.timestampUtc)),
                title = title,
                detail = event.detail,
                isAlert = event.eventType == SUSPICIOUS || event.eventType == PIN_FAILED
            )
        }
    }

    private suspend fun insert(
        dao: LockDao, eventType: String, detail: String, utcMs: Long, packageName: String? = null, metadata: String? = null
    ) {
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = utcMs,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                bootId = "runtime",
                ruleId = null,
                packageName = packageName,
                userSerial = null,
                eventType = eventType,
                detail = detail.take(200),
                metadataJson = metadata
            )
        )
    }
}

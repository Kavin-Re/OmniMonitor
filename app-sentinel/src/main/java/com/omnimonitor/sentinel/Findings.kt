package com.omnimonitor.sentinel

import android.app.NotificationManager
import android.content.Context
import androidx.room.withTransaction
import com.omnimonitor.app.core.notifications.AlertChannel
import com.omnimonitor.app.core.notifications.AlertSpec
import com.omnimonitor.app.core.notifications.OmniAlerts
import com.omnimonitor.app.core.notifications.PostResult

enum class FindingStatus { OPEN, ACKNOWLEDGED, EXPECTED, RESOLVED }

data class Finding(
    val category: String,
    val subject: String,
    val title: String,
    val detail: String,
    val severity: SurveillanceSeverity,
    /** What makes this problem different from another one with the same category and subject. */
    val fingerprint: String = "",
    val signerSha256: String? = null,
    val alert: Boolean = severity == SurveillanceSeverity.CRITICAL,
    /** True for something that happens, such as a recording. It alerts again after a day. False for a lasting state. */
    val recurs: Boolean = false,
    /** Null when the caller already wrote its own line in the timeline. */
    val evidenceSource: String? = null,
    val limitations: String = ""
)

/** The one way to report a problem: each is stored once, and alerts once. */
class FindingSink(
    private val db: SentinelDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val postAlert: (category: String, title: String, body: String) -> Boolean
) {
    private val dao get() = db.findingDao()

    suspend fun report(findings: List<Finding>) = alert(record(findings))

    suspend fun report(finding: Finding) = report(listOf(finding))

    /** Stores the findings and returns those that need an alert. Can be part of a larger transaction. */
    suspend fun record(findings: List<Finding>): List<FindingEntity> = db.withTransaction { findings.mapNotNull { record(it) } }

    /** Alerts that Android or the limit held back stay due, and are tried again when the finding is next seen. */
    suspend fun alert(due: List<FindingEntity>) {
        for ((category, group) in due.groupBy { it.category }) {
            val title = if (group.size == 1) group[0].title else "${group[0].title} (${group.size})"
            val body = group.joinToString("\n") { it.detail }
            if (postAlert(category, title, body)) dao.markAlerted(group.map { it.id }, now())
        }
    }

    /** Tries the alerts again that could not be shown earlier, for example because notifications were off. */
    suspend fun alertHeldBack() = alert(dao.alertsDue())

    /** Adds what happened next to a known finding. It is not a new problem, so it never alerts. */
    suspend fun addDetail(category: String, subject: String, fingerprint: String, detail: String) = db.withTransaction {
        val old = dao.find(category, subject, fingerprint) ?: return@withTransaction
        val nowMs = now()
        dao.update(old.copy(detail = detail, lastSeenMs = nowMs, evidence = evidence(old, nowMs, detail)))
    }

    private fun evidence(old: FindingEntity?, nowMs: Long, detail: String): String =
        (listOf("$nowMs $detail") + old?.evidence.orEmpty().lines().filter { it.isNotBlank() }).take(MAX_EVIDENCE).joinToString("\n")

    private suspend fun record(finding: Finding): FindingEntity? {
        val nowMs = now()
        val old = dao.find(finding.category, finding.subject, finding.fingerprint)
        val opens = old == null || when (FindingStatus.valueOf(old.status)) {
            FindingStatus.OPEN -> false
            FindingStatus.ACKNOWLEDGED -> finding.recurs && nowMs - old.lastSeenMs >= DAY_MS
            FindingStatus.EXPECTED -> nowMs >= (old.expectedUntilMs ?: 0L) || old.signerSha256 != finding.signerSha256
            FindingStatus.RESOLVED -> true
        }
        val alertAgain = opens || (finding.recurs && nowMs - (old?.lastAlertMs ?: nowMs) >= DAY_MS)
        val entity = FindingEntity(
            id = old?.id ?: 0L,
            category = finding.category,
            subject = finding.subject,
            fingerprint = finding.fingerprint,
            severity = finding.severity.name,
            title = finding.title,
            detail = finding.detail,
            evidence = evidence(old, nowMs, finding.detail),
            signerSha256 = finding.signerSha256,
            firstSeenMs = old?.firstSeenMs ?: nowMs,
            lastSeenMs = nowMs,
            occurrences = (old?.occurrences ?: 0) + 1,
            status = if (opens) FindingStatus.OPEN.name else old!!.status,
            lastAlertMs = if (alertAgain) null else old!!.lastAlertMs,
            expectedUntilMs = if (opens) null else old!!.expectedUntilMs
        ).let { it.copy(alertDue = finding.alert && it.status == FindingStatus.OPEN.name && it.lastAlertMs == null) }
        val saved = if (old == null) entity.copy(id = dao.insert(entity)) else entity.also { dao.update(it) }
        if (opens && finding.evidenceSource != null) {
            db.atisEventDao().insert(
                AtisEventEntity(
                    timestampMs = nowMs,
                    eventType = finding.category,
                    packageName = finding.subject,
                    classification = (if (finding.severity == SurveillanceSeverity.CRITICAL) AtisClassification.UNEXPLAINED else AtisClassification.UNUSUAL).label,
                    evidenceSource = finding.evidenceSource,
                    detail = finding.detail,
                    limitations = finding.limitations
                )
            )
        }
        return saved.takeIf { it.alertDue }
    }

    /** After a complete check of [categories]: what was not found this time is over. */
    suspend fun resolveMissing(categories: Set<String>, found: List<Finding>) = db.withTransaction {
        val present = found.map { Triple(it.category, it.subject, it.fingerprint) }.toSet()
        dao.active(categories.toList())
            .filter { Triple(it.category, it.subject, it.fingerprint) !in present }
            .forEach { dao.update(it.copy(status = FindingStatus.RESOLVED.name, alertDue = false)) }
    }

    suspend fun acknowledge(id: Long) = setStatus(id) { it.copy(status = FindingStatus.ACKNOWLEDGED.name, alertDue = false) }

    /** Holds for this app as signed today, and for 90 days. */
    suspend fun markExpected(id: Long) =
        setStatus(id) { it.copy(status = FindingStatus.EXPECTED.name, alertDue = false, expectedUntilMs = now() + EXPECTED_DAYS * DAY_MS) }

    private suspend fun setStatus(id: Long, change: (FindingEntity) -> FindingEntity) = db.withTransaction {
        dao.byId(id)?.let { dao.update(change(it)) }
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60_000L
        const val EXPECTED_DAYS = 90
        private const val MAX_EVIDENCE = 10

        fun create(context: Context): FindingSink {
            val app = context.applicationContext
            return FindingSink(SentinelDatabase.getInstance(app)) { category, title, body -> SentinelAlerts.post(app, category, title, body) }
        }
    }
}

/** OmniSentinel's own kinds of notifications. */
object SentinelChannels {
    val MONITOR = AlertChannel("atis_live_monitor", "ATIS Live Monitor", NotificationManager.IMPORTANCE_LOW)
    val ALERTS = AlertChannel(
        "atis_security_alerts", "ATIS Security Alerts", NotificationManager.IMPORTANCE_HIGH,
        quiet = AlertChannel("atis_security_alerts_quiet", "ATIS Alerts in quiet hours", NotificationManager.IMPORTANCE_LOW),
        quietHoursOn = SentinelAlerts::quietHours
    )
    val UPDATES = AlertChannel("app_updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT)

    /** All of them, so that the user finds each in Android's settings before the first alert. */
    fun ensureAll(context: Context) = listOfNotNull(MONITOR, ALERTS, ALERTS.quiet, UPDATES).forEach { it.ensure(context) }
}

object SentinelAlerts {
    private const val PREFS = "omnisentinel_alerts"
    private const val KEY_QUIET = "quiet_hours"
    private const val ALERT_ID = 5300

    fun quietHours(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_QUIET, false)

    fun setQuietHours(context: Context, on: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_QUIET, on).apply()

    /** False when alerts are refused, switched off for the whole app, or switched off for this kind. */
    fun canShow(context: Context): Boolean = SentinelChannels.ALERTS.canShow(context)

    /** At most one alert a minute and five an hour for each category. Returns whether the user could see it. */
    fun post(context: Context, category: String, title: String, body: String): Boolean = OmniAlerts.post(
        context,
        AlertSpec(
            channel = SentinelChannels.ALERTS,
            key = "finding_$category",
            title = "ATIS Alert: $title",
            body = body,
            route = "findings",
            cooldownMs = 60_000L,
            maxPerHour = 5,
            notificationId = ALERT_ID,
            tag = category
        )
    ) == PostResult.SHOWN
}

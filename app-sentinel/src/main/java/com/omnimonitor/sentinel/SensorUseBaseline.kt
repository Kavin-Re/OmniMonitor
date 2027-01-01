package com.omnimonitor.sentinel

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

/** Compares one use of a camera or microphone with how the same app used it before. */
object SensorUseBaseline {
    const val LEARNING_DAYS = 14
    private const val ENOUGH_USES = 20
    private const val MB = 1024L * 1024L

    /** While [learning], a deviation is shown but never alerts. */
    data class Assessment(val reasons: List<String>, val score: Int, val learning: Boolean) {
        val isDeviation get() = score >= 2
        val shouldAlert get() = !learning && score >= 3
    }

    fun hours(use: SensorUseEntity?): List<Int> = use?.hourCounts?.split(",")?.map { it.toInt() } ?: List(24) { 0 }

    fun hourOf(atMs: Long, zone: ZoneId): Int = Instant.ofEpochMilli(atMs).atZone(zone).hour

    /** [onScreen] is null when it is not known which app was on screen. */
    fun assess(use: SensorUseEntity?, sensor: String, hour: Int, onScreen: Boolean?, learning: Boolean): Assessment {
        val reasons = mutableListOf<String>()
        var score = 0
        if (use == null) {
            reasons += "first ${sensor.lowercase()} use seen, at %02d:00".format(hour)
            score += 2
        } else if (use.uses >= ENOUGH_USES && hours(use)[hour] == 0) {
            reasons += "never used around %02d:00 before".format(hour)
            score += 2
        }
        if (onScreen == false && (use == null || use.onScreenUses * 5 >= use.uses * 4)) {
            reasons += "app not on screen"
            score += 1
        }
        return Assessment(reasons, score, learning)
    }

    fun add(use: SensorUseEntity?, pkg: String, sensor: String, atMs: Long, hour: Int, onScreen: Boolean?): SensorUseEntity {
        val base = use ?: SensorUseEntity(pkg, sensor, 0, 0, atMs, atMs, hours(null).joinToString(","))
        return base.copy(
            uses = base.uses + 1,
            onScreenUses = base.onScreenUses + if (onScreen == true) 1 else 0,
            lastUsedMs = atMs,
            hourCounts = hours(base).mapIndexed { h, count -> if (h == hour) count + 1 else count }.joinToString(",")
        )
    }

    fun isUnusualUpload(use: SensorUseEntity, sentBytes: Long): Boolean =
        sentBytes >= 5 * MB && sentBytes > 3 * maxOf(use.maxSentBytes, MB)
}

/** Classifies each sensor event, stores it, and learns from it. Used by the service and by the open app. */
class SensorEventRecorder(
    private val context: Context,
    private val db: SentinelDatabase,
    private val sink: FindingSink,
    private val scanCalls: () -> CallScanResult = { CallTappingDetector.scan(context) },
    private val zone: ZoneId = ZoneId.systemDefault()
) {
    private val watchedForUploads = ConcurrentHashMap.newKeySet<String>()

    suspend fun record(event: SensorActivationEvent, shizukuAvailable: Boolean): AtisEvidenceItem {
        val calls = scanCalls()
        val pkg = event.attributedPackage
        val foreground = event.foregroundPackage ?: AtisContextCorrelator.resolveForegroundPackage(context, event.timestampMs)
        val counts = pkg != null && !event.isClientSilenced && event.sensorType != SCREEN_CAPTURE
        var assessment: SensorUseBaseline.Assessment? = null
        if (counts) {
            val hour = SensorUseBaseline.hourOf(event.timestampMs, zone)
            val onScreen = if (!event.screenInteractive) false else foreground?.let { it == pkg }
            val learningSince = db.baselineDao().firstSeenMs() ?: event.timestampMs
            val learning = event.timestampMs - learningSince < SensorUseBaseline.LEARNING_DAYS * FindingSink.DAY_MS
            val use = db.sensorUseDao().get(pkg!!, event.sensorType)
            assessment = SensorUseBaseline.assess(use, event.sensorType, hour, onScreen, learning)
            db.sensorUseDao().upsert(SensorUseBaseline.add(use, pkg, event.sensorType, event.timestampMs, hour, onScreen))
        }
        val item = AtisContextCorrelator.classifySensorEvent(
            event = event,
            call = calls.call,
            foregroundPackage = foreground,
            shizukuAvailable = shizukuAvailable,
            deviationReasons = assessment?.takeIf { it.isDeviation }?.reasons.orEmpty()
        )
        db.atisEventDao().insert(item.toEntity())

        if (event.sensorType == SCREEN_CAPTURE && pkg != null) {
            sink.report(
                Finding(
                    category = SCREEN_CAPTURE,
                    subject = pkg,
                    title = "An app captures your screen",
                    detail = "$pkg can see what is on your screen.",
                    severity = SurveillanceSeverity.WARNING,
                    signerSha256 = signerOf(pkg),
                    alert = true,
                    recurs = true,
                    limitations = CAPTURE_LIMIT
                )
            )
            return item
        }
        val unexplained = item.classification == AtisClassification.UNEXPLAINED
        if (unexplained || (item.classification == AtisClassification.UNUSUAL && assessment?.shouldAlert == true)) {
            sink.report(
                Finding(
                    category = event.sensorType,
                    subject = pkg ?: UNKNOWN_APP,
                    fingerprint = if (!event.screenInteractive) "screen-off" else if (calls.call.isActive) "call" else "unusual",
                    title = item.plainHeadline,
                    detail = "${item.detail}. ${item.limitations}",
                    severity = if (unexplained) SurveillanceSeverity.CRITICAL else SurveillanceSeverity.WARNING,
                    signerSha256 = signerOf(pkg),
                    alert = true,
                    recurs = true
                )
            )
        }
        reportCalls(calls)
        return item
    }

    suspend fun reportCalls(scan: CallScanResult) {
        sink.report(
            scan.findings.filter { it.severity == SurveillanceSeverity.CRITICAL }.flatMap { found ->
                found.suspiciousPackages.map { pkg ->
                    Finding(
                        category = "CALL_CONTEXT",
                        subject = pkg,
                        title = found.title,
                        detail = found.detail,
                        severity = found.severity,
                        signerSha256 = signerOf(pkg),
                        recurs = true,
                        evidenceSource = "TelephonyManager / AudioManager",
                        limitations = "Another app recorded during a call. Check whether you started it."
                    )
                }
            }
        )
    }

    suspend fun ended(use: SensorUseEnded) {
        if (use.sensorType == SCREEN_CAPTURE) {
            val detail = "${use.packageName} captured your screen for about ${maxOf(1L, use.durationMs / 60_000L)} min and has stopped."
            sink.addDetail(SCREEN_CAPTURE, use.packageName, "", detail)
            db.atisEventDao().insert(
                AtisEventEntity(
                    timestampMs = System.currentTimeMillis(),
                    eventType = SCREEN_CAPTURE,
                    packageName = use.packageName,
                    classification = AtisClassification.UNUSUAL.label,
                    evidenceSource = "Shizuku dumpsys",
                    detail = detail,
                    limitations = CAPTURE_LIMIT
                )
            )
            return
        }
        val known = db.sensorUseDao().get(use.packageName, use.sensorType) ?: return
        db.sensorUseDao().upsert(known.copy(timedUses = known.timedUses + 1, totalDurationMs = known.totalDurationMs + use.durationMs))
    }

    /** Waits ten minutes, then compares what the app sent with its normal amount. [sentBytes] is a running total, or null. */
    suspend fun watchUpload(event: SensorActivationEvent, sentBytes: (pkg: String) -> Long? = { totalSentBytes(event.timestampMs, it) }) {
        val pkg = event.attributedPackage ?: return
        if (event.isClientSilenced || !watchedForUploads.add(pkg)) return
        try {
            val before = sentBytes(pkg) ?: return
            delay(UPLOAD_WINDOW_MS)
            val sent = (sentBytes(pkg) ?: return) - before
            val use = db.sensorUseDao().get(pkg, event.sensorType) ?: return
            if (SensorUseBaseline.isUnusualUpload(use, sent)) {
                val learning = System.currentTimeMillis() - (db.baselineDao().firstSeenMs() ?: event.timestampMs) <
                    SensorUseBaseline.LEARNING_DAYS * FindingSink.DAY_MS
                sink.report(
                    Finding(
                        category = "SENSOR_UPLOAD",
                        subject = pkg,
                        fingerprint = event.sensorType,
                        title = "Large upload after ${event.sensorType.lowercase()} use",
                        detail = "$pkg sent ${sent / (1024 * 1024)} MB within 10 minutes after it used the ${event.sensorType.lowercase()}.",
                        severity = SurveillanceSeverity.WARNING,
                        signerSha256 = signerOf(pkg),
                        alert = !learning,
                        recurs = true,
                        evidenceSource = "NetworkStatsManager",
                        limitations = "Backups and video calls also send a lot. Android does not say what was sent."
                    )
                )
            }
            if (sent > use.maxSentBytes) db.sensorUseDao().upsert(use.copy(maxSentBytes = sent))
        } finally {
            watchedForUploads.remove(pkg)
        }
    }

    private fun totalSentBytes(sinceMs: Long, pkg: String): Long? =
        CausalityAndPersistenceAuditor.sentBytes(context, pkg, sinceMs - 3 * 60 * 60_000L, System.currentTimeMillis())

    private suspend fun signerOf(pkg: String?): String? = pkg?.let { db.baselineDao().getBaseline(it)?.signerSha256 }

    companion object {
        const val SCREEN_CAPTURE = "SCREEN_CAPTURE"
        private const val CAPTURE_LIMIT = "Calls, casting and recorders do this too. A capture shorter than a minute can be missed."
        const val UNKNOWN_APP = "unknown"
        const val UPLOAD_WINDOW_MS = 10 * 60_000L
    }
}

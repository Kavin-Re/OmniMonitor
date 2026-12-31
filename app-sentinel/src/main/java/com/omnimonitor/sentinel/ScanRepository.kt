package com.omnimonitor.sentinel

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanReport(
    val atMs: Long,
    val calls: CallScanResult?,
    val audit: PersistenceAuditReport?,
    val radio: List<RfIntegrityResult>,
    val apps: List<AppIdentityRecord>,
    val failedSteps: List<String>
)

/** The one scan, for the open app and for the hourly check. What it finds is stored before anyone sees it. */
class ScanRepository(
    private val db: SentinelDatabase,
    private val sink: FindingSink,
    private val inspectApps: () -> List<AppIdentityRecord>,
    private val audit: (List<SensorActivationEvent>) -> PersistenceAuditReport,
    private val scanCalls: () -> CallScanResult,
    private val reportCalls: suspend (CallScanResult) -> Unit,
    private val checkRadio: suspend (onResult: suspend (List<RfIntegrityResult>) -> Unit) -> List<RfIntegrityResult>,
    private val checkSilentSms: suspend (onNew: suspend (Int) -> Unit) -> Unit,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val lock = Mutex()
    private var last: ScanReport? = null

    /** Returns the last report when it is under 30 seconds old, unless the user asked with [force]. */
    suspend fun runScan(recentSensorEvents: List<SensorActivationEvent> = emptyList(), force: Boolean = false): ScanReport {
        val askedAtMs = now()
        return lock.withLock {
            // A scan that was running while this one waited is fresh enough, also for the user.
            last?.takeIf { it.atMs >= askedAtMs || (!force && now() - it.atMs in 0 until MIN_GAP_MS) } ?: scan(recentSensorEvents).also { last = it }
        }
    }

    private suspend fun scan(recentSensorEvents: List<SensorActivationEvent>): ScanReport {
        val failed = mutableListOf<String>()
        suspend fun <T> step(name: String, block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed += name
            null
        }

        val apps = step("apps") { inspectApps() }
        if (apps != null) step("app changes") { saveAppChanges(apps) }
        val report = step("app risks") { audit(recentSensorEvents) }
        if (report != null) step("app risks") {
            val signers = apps.orEmpty().associate { it.packageName to it.signingCertSha256 }
            val found = report.risks.filter { it.severity != SurveillanceSeverity.INFO }.map { risk ->
                Finding(
                    category = risk.category,
                    subject = risk.subject,
                    fingerprint = risk.fingerprint,
                    title = CausalityAndPersistenceAuditor.title(risk.category),
                    detail = risk.detail,
                    severity = risk.severity,
                    signerSha256 = signers[risk.subject],
                    evidenceSource = "PersistenceAuditor",
                    limitations = "Shows a setting or permission that can be misused. Check whether you chose it."
                )
            }
            sink.report(found)
            sink.resolveMissing(CausalityAndPersistenceAuditor.CATEGORIES, found)
        }
        step("silent messages") {
            checkSilentSms { count ->
                sink.report(
                    Finding(
                        category = "SILENT_SMS",
                        subject = "Mobile network",
                        title = "Silent text message received",
                        detail = "$count silent (type 0) message(s) in the radio log",
                        severity = SurveillanceSeverity.WARNING,
                        alert = true,
                        recurs = true,
                        evidenceSource = "Radio log through Shizuku",
                        limitations = "Networks also use silent messages for tests and SIM updates."
                    )
                )
            }
        }
        val radio = step("mobile network") { checkRadio { sink.report(RadioWatch.findings(it)) } }.orEmpty()
        val calls = step("calls") { scanCalls().also { reportCalls(it) } }
        step("clean-up") {
            val cutoff = now() - KEEP_DAYS * FindingSink.DAY_MS
            db.atisEventDao().pruneOlderThan(cutoff)
            db.findingDao().pruneResolved(cutoff)
        }
        return ScanReport(now(), calls, report, radio, apps.orEmpty(), failed.distinct())
    }

    /** The baseline and what changed are saved together, so a change can never be learned without being recorded. */
    private suspend fun saveAppChanges(apps: List<AppIdentityRecord>) {
        val due = db.withTransaction {
            val changes = AtisBaselineEngine.syncBaselines(db.baselineDao(), apps, now())
            for (change in changes) {
                val signer = change.changeType == "SIGNER_CHANGED"
                db.atisEventDao().insert(
                    AtisEventEntity(
                        timestampMs = change.timestampMs,
                        eventType = change.changeType,
                        packageName = change.packageName,
                        classification = (if (signer) AtisClassification.UNEXPLAINED else AtisClassification.UNUSUAL).label,
                        evidenceSource = "PackageManager + BaselineDiff",
                        detail = change.detail,
                        limitations = "Shows the difference between two scans."
                    )
                )
            }
            sink.record(
                changes.filter { it.changeType == "SIGNER_CHANGED" }.map {
                    Finding(
                        category = it.changeType,
                        subject = it.packageName,
                        fingerprint = it.detail,
                        title = "App signed by someone else",
                        detail = "${it.packageName}: ${it.detail}",
                        severity = SurveillanceSeverity.CRITICAL
                    )
                }
            )
        }
        sink.alert(due)
    }

    companion object {
        private const val MIN_GAP_MS = 30_000L
        private const val KEEP_DAYS = 30L

        @Volatile
        private var instance: ScanRepository? = null

        fun get(context: Context): ScanRepository = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context): ScanRepository {
            val db = SentinelDatabase.getInstance(app)
            val sink = FindingSink.create(app)
            val recorder = SensorEventRecorder(app, db, sink)
            return ScanRepository(
                db = db,
                sink = sink,
                inspectApps = { AppIdentityInspector.inspectInstalledApps(app, includeSystemApps = false) },
                audit = { CausalityAndPersistenceAuditor.runAudit(app, it) },
                scanCalls = { CallTappingDetector.scan(app) },
                reportCalls = recorder::reportCalls,
                checkRadio = { onResult -> RadioWatch.check(app, SentinelMonitorService.isRunning.value, onResult = onResult) },
                checkSilentSms = { onNew -> SilentSmsLog.of(app)?.check(onNew) }
            )
        }
    }
}

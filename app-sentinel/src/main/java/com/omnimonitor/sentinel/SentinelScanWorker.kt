package com.omnimonitor.sentinel

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class SentinelScanWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val db = SentinelDatabase.getInstance(applicationContext)
        val eventDao = db.atisEventDao()
        val baselineDao = db.baselineDao()

        runCatching {
            val apps = AppIdentityInspector.inspectInstalledApps(applicationContext, includeSystemApps = false)
            val changes = AtisBaselineEngine.syncBaselines(baselineDao, apps)
            changes.forEach { ch ->
                eventDao.insert(
                    AtisEventEntity(
                        timestampMs = ch.timestampMs,
                        eventType = ch.changeType,
                        packageName = ch.packageName,
                        classification = if (ch.changeType == "SIGNER_CHANGED") {
                            AtisClassification.UNEXPLAINED.label
                        } else {
                            AtisClassification.UNUSUAL.label
                        },
                        evidenceSource = "PackageManager + BaselineDiff",
                        detail = ch.detail,
                        limitations = "Baseline diff reflects changes observed between OmniSentinel scan intervals."
                    )
                )
            }
            val audit = CausalityAndPersistenceAuditor.runAudit(applicationContext)
            audit.risks.filter { it.severity == SurveillanceSeverity.CRITICAL }.forEach { r ->
                eventDao.insert(
                    AtisEventEntity(
                        timestampMs = audit.timestampMs,
                        eventType = r.category,
                        packageName = r.subject,
                        classification = AtisClassification.UNEXPLAINED.label,
                        evidenceSource = "PersistenceAuditor",
                        detail = r.detail,
                        limitations = "Indicates persistent configuration risk; requires owner verification."
                    )
                )
            }
            val silentSmsHits = RfAndGnssIntegrityMonitor.checkNewSilentSmsViaShizuku(applicationContext)
            if (silentSmsHits > 0) {
                eventDao.insert(
                    AtisEventEntity(
                        timestampMs = System.currentTimeMillis(),
                        eventType = "SILENT_SMS",
                        packageName = null,
                        classification = AtisClassification.UNUSUAL.label,
                        evidenceSource = "ShizukuRadioLog",
                        detail = "Detected $silentSmsHits Type-0 silent SMS indicator(s) in radio log",
                        limitations = "Some carriers/OTA SIM updates also use Type-0 SMS; correlate with cell transitions."
                    )
                )
            }
            val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60_000L
            eventDao.pruneOlderThan(cutoff)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "atis_periodic_scan"

        fun schedule(context: Context) {
            val constraints = androidx.work.Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<SentinelScanWorker>(60, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}

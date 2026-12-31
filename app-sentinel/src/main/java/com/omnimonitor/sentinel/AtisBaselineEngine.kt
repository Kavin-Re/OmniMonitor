package com.omnimonitor.sentinel

/**
 * ATIS Section 3.4 — Behavioural Baseline & Change-Detection Engine.
 * Tracks per-app permission/signer baselines over time and flags:
 * - Permission escalations (new sensitive/special grants)
 * - Signer certificate changes (critical integrity anomaly)
 * - Newly installed user apps
 *
 * How apps use the camera and microphone is judged in [SensorUseBaseline].
 */
object AtisBaselineEngine {
    /** Marks fingerprints that list every kind of special access. Older ones missed most of it. */
    private const val COMPLETE = "v2"

    fun buildPermFingerprint(record: AppIdentityRecord): String {
        val perms = record.grantedSensitivePermissions.sorted().joinToString(",")
        val special = record.specialAccessGrants.sorted().joinToString(",")
        return "$perms|$special|$COMPLETE"
    }

    fun diffAgainstBaseline(
        existing: AppBaselineEntity?,
        current: AppIdentityRecord,
        nowMs: Long
    ): Pair<AppBaselineEntity, List<PermissionChangeEntity>> {
        val newFp = buildPermFingerprint(current)
        val changes = mutableListOf<PermissionChangeEntity>()

        if (existing == null) {
            val baseline = AppBaselineEntity(
                packageName = current.packageName,
                firstSeenMs = nowMs,
                lastSeenMs = nowMs,
                versionCode = current.versionCode,
                signerSha256 = current.signingCertSha256,
                permFingerprint = newFp,
                sampleCount = 1
            )
            return baseline to changes
        }

        if (existing.signerSha256 != null &&
            current.signingCertSha256 != null &&
            existing.signerSha256 != current.signingCertSha256
        ) {
            changes += PermissionChangeEntity(
                timestampMs = nowMs,
                packageName = current.packageName,
                changeType = "SIGNER_CHANGED",
                detail = "Signing cert changed from ${existing.signerSha256.take(16)} to ${current.signingCertSha256.take(16)}"
            )
        }

        if (existing.permFingerprint != newFp) {
            val oldSet = existing.permFingerprint.split("|", ",").filter { it.isNotBlank() }.toSet()
            val newSet = newFp.split("|", ",").filter { it.isNotBlank() }.toSet()
            val alreadyThere = if (COMPLETE in oldSet) emptySet() else current.specialAccessGrants.toSet() + COMPLETE
            val added = newSet - oldSet - alreadyThere
            if (added.isNotEmpty()) {
                changes += PermissionChangeEntity(
                    timestampMs = nowMs,
                    packageName = current.packageName,
                    changeType = "PERM_ESCALATION",
                    detail = "Newly granted: ${added.joinToString()}"
                )
            }
        }

        if (current.versionCode != existing.versionCode) {
            changes += PermissionChangeEntity(
                timestampMs = nowMs,
                packageName = current.packageName,
                changeType = "VERSION_UPDATED",
                detail = "Version code ${existing.versionCode} -> ${current.versionCode}"
            )
        }

        val updated = existing.copy(
            lastSeenMs = nowMs,
            versionCode = current.versionCode,
            signerSha256 = current.signingCertSha256 ?: existing.signerSha256,
            permFingerprint = newFp,
            sampleCount = existing.sampleCount + 1
        )
        return updated to changes
    }

    suspend fun syncBaselines(
        dao: AtisBaselineDao,
        records: List<AppIdentityRecord>,
        nowMs: Long = System.currentTimeMillis()
    ): List<PermissionChangeEntity> {
        val existingMap = dao.getAllBaselines().associateBy { it.packageName }
        val isFirstRun = existingMap.isEmpty()
        val allChanges = mutableListOf<PermissionChangeEntity>()

        records.forEach { rec ->
            val prev = existingMap[rec.packageName]
            if (!isFirstRun && prev == null) {
                val newAppChange = PermissionChangeEntity(
                    timestampMs = nowMs,
                    packageName = rec.packageName,
                    changeType = "NEW_APP",
                    detail = "Newly observed app (${rec.appLabel} v${rec.versionName}, installer=${rec.installerPackage ?: "unknown"})"
                )
                dao.insertChange(newAppChange)
                allChanges += newAppChange
            }
            val (updated, diffs) = diffAgainstBaseline(prev, rec, nowMs)
            dao.upsertBaseline(updated)
            diffs.forEach { diff ->
                dao.insertChange(diff)
                allChanges += diff
            }
        }
        return allChanges
    }
}

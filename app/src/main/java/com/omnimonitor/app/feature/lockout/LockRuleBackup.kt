package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockRuleEntity

object LockRuleBackup {
    fun exportRules(rules: List<LockRuleEntity>): String {
        return rules.joinToString("\n") { r ->
            listOf(
                r.ruleId,
                r.name.replace("|", "/"),
                r.isPoolRule,
                r.dailyBudgetMs,
                r.maxSessionMs,
                r.cooldownMinutes,
                r.gapForgivenessMs,
                r.zoneId,
                r.resetHour,
                r.rolloverEnabled,
                r.enabled,
                r.strictMode,
                r.updatedAtUtc
            ).joinToString("|")
        }
    }

    fun parseRules(serialized: String): List<LockRuleEntity> {
        return serialized.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val p = line.split("|")
                require(p.size == 13) { "Invalid rule backup line" }
                LockRuleEntity(
                    ruleId = p[0],
                    name = p[1],
                    isPoolRule = p[2].toBooleanStrict(),
                    dailyBudgetMs = p[3].toLong(),
                    maxSessionMs = p[4].toLong(),
                    cooldownMinutes = p[5].toInt(),
                    gapForgivenessMs = p[6].toLong(),
                    zoneId = p[7],
                    resetHour = p[8].toInt(),
                    rolloverEnabled = p[9].toBooleanStrict(),
                    enabled = p[10].toBooleanStrict(),
                    strictMode = p[11].toBooleanStrict(),
                    updatedAtUtc = p[12].toLong()
                )
            }
    }

    fun authorizeImport(
        existingRules: List<LockRuleEntity>,
        serialized: String,
        authGranted: Boolean
    ): PolicyMutationResult {
        val imported = runCatching { parseRules(serialized) }.getOrNull()
            ?: return PolicyMutationResult.Denied("INVALID_BACKUP", listOf("PARSE_ERROR"))
        return LockPolicyEngine.authorizeBackupMerge(
            existingRules = existingRules.associateBy { it.ruleId },
            importedRules = imported,
            authGranted = authGranted
        )
    }
}

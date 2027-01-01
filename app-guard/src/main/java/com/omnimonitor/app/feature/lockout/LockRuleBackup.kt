package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockRuleEntity

object LockRuleBackup {
    private val RULE_ID_REGEX = Regex("^[a-zA-Z0-9_\\-]{1,48}$")

    fun exportRules(rules: List<LockRuleEntity>): String {
        return rules.joinToString("\n") { r ->
            listOf(
                r.ruleId,
                r.name.replace("|", "/").replace("\n", " ").replace("\r", " "),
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
                r.updatedAtUtc,
                r.weekendOnly
            ).joinToString("|")
        }
    }

    fun parseRules(serialized: String): List<LockRuleEntity> {
        return serialized.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                val p = line.split("|")
                // The weekend plan was added later, so older backups have one field less.
                require(p.size == 13 || p.size == 14) { "Invalid rule backup line" }
                val ruleId = p[0]
                require(RULE_ID_REGEX.matches(ruleId)) { "Invalid ruleId" }
                val dailyBudgetMs = p[3].toLong().also { require(it in 0L..86_400_000L) { "Invalid dailyBudgetMs" } }
                val maxSessionMs = p[4].toLong().also { require(it in 0L..86_400_000L) { "Invalid maxSessionMs" } }
                val cooldownMinutes = p[5].toInt().also { require(it in 0..1440) { "Invalid cooldownMinutes" } }
                val gapForgivenessMs = p[6].toLong().also { require(it in 0L..3_600_000L) { "Invalid gapForgivenessMs" } }
                val zoneId = java.time.ZoneId.of(p[7]).id
                val resetHour = p[8].toInt().also { require(it in 0..23) { "Invalid resetHour" } }
                LockRuleEntity(
                    ruleId = ruleId,
                    name = p[1],
                    isPoolRule = p[2].toBooleanStrict(),
                    dailyBudgetMs = dailyBudgetMs,
                    maxSessionMs = maxSessionMs,
                    cooldownMinutes = cooldownMinutes,
                    gapForgivenessMs = gapForgivenessMs,
                    zoneId = zoneId,
                    resetHour = resetHour,
                    rolloverEnabled = p[9].toBooleanStrict(),
                    enabled = p[10].toBooleanStrict(),
                    strictMode = p[11].toBooleanStrict(),
                    updatedAtUtc = p[12].toLong(),
                    weekendOnly = p.getOrNull(13)?.toBooleanStrict() ?: false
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

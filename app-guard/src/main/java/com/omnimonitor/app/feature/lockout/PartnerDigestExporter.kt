package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.database.entity.LockEventEntity
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity

object PartnerDigestExporter {
    fun neutralizeCsvCell(raw: String): String {
        val trimmed = raw.trimStart()
        val needsPrefix = trimmed.startsWith("=") ||
            trimmed.startsWith("+") ||
            trimmed.startsWith("-") ||
            trimmed.startsWith("@") ||
            raw.startsWith("\t") ||
            raw.startsWith("\r")
        val safe = if (needsPrefix) "'$raw" else raw
        return "\"${safe.replace("\"", "\"\"")}\""
    }

    /**
     * Privacy-minimal CSV digest: reports rule budgets, usage %, and lock/pass/break-glass counts
     * without leaking individual app titles, notification content, or browsing URLs.
     */
    fun exportPrivacyMinimalCsv(
        rules: List<LockRuleEntity>,
        usages: List<LockPoolUsageEntity>,
        events: List<LockEventEntity>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("rule_id,rule_name,cycle_key,used_minutes,budget_minutes,lock_events,pass_events,break_glass_events")
        for (rule in rules) {
            val usage = usages.firstOrNull {
                it.ruleId == rule.ruleId && it.packageName == LockPolicyEngine.UNION_PACKAGE
            }
            val usedMin = (usage?.usedMs ?: 0L) / 60_000L
            val budgetMin = (usage?.let { WeekendPool.plannedBudgetMs(rule, it.cycleKey) } ?: rule.dailyBudgetMs) / 60_000L
            val ruleEvents = events.filter { it.ruleId == rule.ruleId }
            val lockCount = ruleEvents.count { it.eventType.contains("LOCK") || it.eventType == "PM_SUSPENDED" }
            val passCount = ruleEvents.count { it.eventType.contains("PASS") }
            val breakGlassCount = ruleEvents.count { it.eventType == "BREAK_GLASS" }

            sb.appendLine(
                listOf(
                    neutralizeCsvCell(rule.ruleId),
                    neutralizeCsvCell(rule.name),
                    neutralizeCsvCell(usage?.cycleKey ?: "NONE"),
                    usedMin.toString(),
                    budgetMin.toString(),
                    lockCount.toString(),
                    passCount.toString(),
                    breakGlassCount.toString()
                ).joinToString(",")
            )
        }
        return sb.toString()
    }
}

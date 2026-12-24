package com.omnimonitor.app.core.rules

data class AlertRule(
    val id: String,
    val metricName: String,
    val triggerAbove: Double,
    val clearBelow: Double,
    val cooldownMs: Long,
    val enabled: Boolean = true
)

data class RuleEvalState(
    val active: Boolean = false,
    val lastTriggeredUtc: Long = 0L
)

data class RuleEvalResult(
    val fired: Boolean,
    val nextState: RuleEvalState,
    val reason: String
)

object AutomationRulesEngine {
    @Volatile
    var globalKillSwitch: Boolean = false

    fun evaluate(
        rule: AlertRule,
        currentValue: Double,
        state: RuleEvalState,
        nowUtcMs: Long
    ): RuleEvalResult {
        if (globalKillSwitch || !rule.enabled) {
            return RuleEvalResult(false, state.copy(active = false), "DISABLED_OR_KILL_SWITCH")
        }

        if (state.active) {
            return if (currentValue <= rule.clearBelow) {
                RuleEvalResult(false, state.copy(active = false), "CLEARED_BELOW_HYSTERESIS")
            } else {
                RuleEvalResult(false, state, "ALREADY_ACTIVE_HYSTERESIS")
            }
        }

        if (currentValue >= rule.triggerAbove) {
            if (nowUtcMs - state.lastTriggeredUtc < rule.cooldownMs) {
                return RuleEvalResult(false, state, "COOLDOWN_ACTIVE")
            }
            return RuleEvalResult(
                fired = true,
                nextState = RuleEvalState(active = true, lastTriggeredUtc = nowUtcMs),
                reason = "TRIGGERED"
            )
        }

        return RuleEvalResult(false, state, "BELOW_THRESHOLD")
    }
}

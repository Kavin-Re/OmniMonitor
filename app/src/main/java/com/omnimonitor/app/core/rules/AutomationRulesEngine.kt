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

data class AutomationRecipe(
    val id: String,
    val title: String,
    val description: String,
    val defaultEnabled: Boolean
)

object AutomationRulesEngine {
    @Volatile
    var globalKillSwitch: Boolean = false

    val builtInRecipes: List<AutomationRecipe> = listOf(
        AutomationRecipe("night_guard", "Night Guard (22:30–06:30)", "Gentle focus guard & bedtime wind-down", true),
        AutomationRecipe("data_saver", "Data Saver (80% Quota)", "P2 alert + quick Firewall link at 80% mobile quota", true),
        AutomationRecipe("hotspot_watch", "Hotspot Watch (>30m)", "Notify if AP stays active longer than 30 minutes", false),
        AutomationRecipe("new_game_catch", "New Game Catch", "Flag newly installed games for Focus Pool review", true),
        AutomationRecipe("daily_checkin", "Morning / Evening Check-In", "Calm P3 digest summary at 08:30 and 21:00", false)
    )

    fun getEnabledRecipeIds(context: android.content.Context): Set<String> {
        val prefs = context.getSharedPreferences("omni_recipes", android.content.Context.MODE_PRIVATE)
        val saved = prefs.getStringSet("enabled_ids", null)
        return saved ?: builtInRecipes.filter { it.defaultEnabled }.map { it.id }.toSet()
    }

    fun setRecipeEnabled(context: android.content.Context, id: String, enabled: Boolean): Set<String> {
        val current = getEnabledRecipeIds(context).toMutableSet()
        if (enabled) current.add(id) else current.remove(id)
        context.getSharedPreferences("omni_recipes", android.content.Context.MODE_PRIVATE)
            .edit().putStringSet("enabled_ids", current).apply()
        return current
    }

    fun evaluate(
        rule: AlertRule,
        currentValue: Double,
        state: RuleEvalState,
        nowUtcMs: Long
    ): RuleEvalResult {
        if (globalKillSwitch || !rule.enabled) {
            return RuleEvalResult(false, state.copy(active = false), "DISABLED_OR_KILL_SWITCH")
        }
        if (!currentValue.isFinite()) {
            return RuleEvalResult(false, state, "NON_FINITE_VALUE")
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

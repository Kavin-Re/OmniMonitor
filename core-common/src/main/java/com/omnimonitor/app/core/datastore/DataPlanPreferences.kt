package com.omnimonitor.app.core.datastore

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class AppExperienceMode(val key: String, val label: String) {
    FULL_MONITOR("full_monitor", "Full Device Monitor"),
    FOCUS_FIRST("focus_first", "Focus & Shared Mode");

    companion object {
        fun fromKey(key: String?): AppExperienceMode =
            entries.firstOrNull { it.key == key } ?: FULL_MONITOR
    }
}

private val Context.dataStore by preferencesDataStore(
    name = "omnimonitor_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

data class DataPlanSettings(
    val mobileQuotaMb: Long = 10_240L, // 10 GB default
    val wifiQuotaMb: Long = 102_400L,  // 100 GB default
    val billingCycleStartDay: Int = 1,
    val warnAt80Percent: Boolean = true,
    val warnAt100Percent: Boolean = true,
    val lastWarnedCyclePercent: Int = 0,
    /** First day of the billing cycle that [lastWarnedCyclePercent] belongs to. */
    val lastWarnedCycleKey: String? = null,
    val usageIngestionCheckpointUtc: Long = 0L,
    /** Uptime and start of the phone at that checkpoint. They tell whether the clock was changed since then. */
    val usageCheckpointElapsedMs: Long = 0L,
    val usageCheckpointBootId: String? = null,
    val storeNotificationTitles: Boolean = false,
    val notificationRetentionDays: Int = 14,
    val pinnedRoutes: Set<String> = emptySet(),
    val themeMode: OmniThemeMode = OmniThemeMode.CHARCOAL_DARK,
    val useDynamicColor: Boolean = false,
    val appExperienceMode: AppExperienceMode = AppExperienceMode.FULL_MONITOR,
    val onboardingCompleted: Boolean = false
)

class DataPlanPreferences(private val context: Context) {
    private object Keys {
        val MOBILE_QUOTA_MB = longPreferencesKey("mobile_quota_mb")
        val WIFI_QUOTA_MB = longPreferencesKey("wifi_quota_mb")
        val BILLING_CYCLE_DAY = intPreferencesKey("billing_cycle_day")
        val WARN_80 = booleanPreferencesKey("warn_80")
        val WARN_100 = booleanPreferencesKey("warn_100")
        val LAST_WARNED_PCT = intPreferencesKey("last_warned_pct")
        val LAST_WARNED_CYCLE = stringPreferencesKey("last_warned_cycle")
        val USAGE_CHECKPOINT_UTC = longPreferencesKey("usage_checkpoint_utc")
        val USAGE_CHECKPOINT_ELAPSED = longPreferencesKey("usage_checkpoint_elapsed")
        val USAGE_CHECKPOINT_BOOT = stringPreferencesKey("usage_checkpoint_boot")
        val STORE_NOTIF_TITLES = booleanPreferencesKey("store_notif_titles")
        val NOTIF_RETENTION_DAYS = intPreferencesKey("notif_retention_days")
        val PINNED_ROUTES = stringSetPreferencesKey("pinned_routes")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("use_dynamic_color")
        val APP_EXPERIENCE_MODE = stringPreferencesKey("app_experience_mode")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
    }

    val settings: Flow<DataPlanSettings> = context.dataStore.data.map { prefs ->
        DataPlanSettings(
            mobileQuotaMb = prefs[Keys.MOBILE_QUOTA_MB] ?: 10_240L,
            wifiQuotaMb = prefs[Keys.WIFI_QUOTA_MB] ?: 102_400L,
            billingCycleStartDay = (prefs[Keys.BILLING_CYCLE_DAY] ?: 1).coerceIn(1, 28),
            warnAt80Percent = prefs[Keys.WARN_80] ?: true,
            warnAt100Percent = prefs[Keys.WARN_100] ?: true,
            lastWarnedCyclePercent = prefs[Keys.LAST_WARNED_PCT] ?: 0,
            lastWarnedCycleKey = prefs[Keys.LAST_WARNED_CYCLE],
            usageIngestionCheckpointUtc = prefs[Keys.USAGE_CHECKPOINT_UTC] ?: 0L,
            usageCheckpointElapsedMs = prefs[Keys.USAGE_CHECKPOINT_ELAPSED] ?: 0L,
            usageCheckpointBootId = prefs[Keys.USAGE_CHECKPOINT_BOOT],
            storeNotificationTitles = prefs[Keys.STORE_NOTIF_TITLES] ?: false,
            notificationRetentionDays = prefs[Keys.NOTIF_RETENTION_DAYS] ?: 14,
            pinnedRoutes = prefs[Keys.PINNED_ROUTES] ?: emptySet(),
            themeMode = OmniThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            useDynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            appExperienceMode = AppExperienceMode.fromKey(prefs[Keys.APP_EXPERIENCE_MODE]),
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false
        )
    }

    suspend fun togglePinnedRoute(route: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.PINNED_ROUTES] ?: emptySet()
            prefs[Keys.PINNED_ROUTES] = if (route in current) current - route else current + route
        }
    }

    suspend fun updateDataPlan(
        mobileQuotaMb: Long,
        wifiQuotaMb: Long,
        billingCycleStartDay: Int,
        warnAt80: Boolean,
        warnAt100: Boolean
    ) {
        context.dataStore.edit { prefs ->
            val samePlan = prefs[Keys.MOBILE_QUOTA_MB] == mobileQuotaMb.coerceAtLeast(100L) &&
                prefs[Keys.BILLING_CYCLE_DAY] == billingCycleStartDay.coerceIn(1, 28)
            if (!samePlan) {
                prefs.remove(Keys.LAST_WARNED_PCT)
                prefs.remove(Keys.LAST_WARNED_CYCLE)
            }
            prefs[Keys.MOBILE_QUOTA_MB] = mobileQuotaMb.coerceAtLeast(100L)
            prefs[Keys.WIFI_QUOTA_MB] = wifiQuotaMb.coerceAtLeast(100L)
            prefs[Keys.BILLING_CYCLE_DAY] = billingCycleStartDay.coerceIn(1, 28)
            prefs[Keys.WARN_80] = warnAt80
            prefs[Keys.WARN_100] = warnAt100
        }
    }

    suspend fun setLastWarned(percent: Int, cycleKey: String) {
        context.dataStore.edit {
            it[Keys.LAST_WARNED_PCT] = percent
            it[Keys.LAST_WARNED_CYCLE] = cycleKey
        }
    }

    suspend fun setUsageCheckpoint(utcMs: Long, elapsedMs: Long, bootId: String) {
        context.dataStore.edit {
            it[Keys.USAGE_CHECKPOINT_UTC] = utcMs
            it[Keys.USAGE_CHECKPOINT_ELAPSED] = elapsedMs
            it[Keys.USAGE_CHECKPOINT_BOOT] = bootId
        }
    }

    suspend fun setNotificationPrivacy(storeTitles: Boolean, retentionDays: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.STORE_NOTIF_TITLES] = storeTitles
            prefs[Keys.NOTIF_RETENTION_DAYS] = retentionDays.coerceIn(1, 90)
        }
    }

    suspend fun setThemeMode(mode: OmniThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.key }
    }

    suspend fun setUseDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun setAppExperienceMode(mode: AppExperienceMode) {
        setAppExperienceModeSync(context, mode)
        context.dataStore.edit { it[Keys.APP_EXPERIENCE_MODE] = mode.key }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        setOnboardingCompletedSync(context, completed)
        context.dataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    companion object {
        private const val SYNC_PREFS = "omni_app_experience"
        private const val SYNC_KEY_MODE = "mode"
        private const val SYNC_KEY_ONBOARDING = "onboarding_completed"

        fun getAppExperienceModeSync(context: Context): AppExperienceMode {
            val key = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getString(SYNC_KEY_MODE, null)
            return AppExperienceMode.fromKey(key)
        }

        fun setAppExperienceModeSync(context: Context, mode: AppExperienceMode) {
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .edit().putString(SYNC_KEY_MODE, mode.key).commit()
        }

        fun isOnboardingCompletedSync(context: Context): Boolean {
            return context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(SYNC_KEY_ONBOARDING, false)
        }

        fun setOnboardingCompletedSync(context: Context, completed: Boolean) {
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(SYNC_KEY_ONBOARDING, completed).commit()
        }
    }
}

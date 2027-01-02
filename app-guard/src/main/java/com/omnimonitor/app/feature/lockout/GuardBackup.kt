package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.net.VpnService
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.resilience.DatabaseBackup
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

object GuardBackup {
    const val MIN_PASSPHRASE = 6
    private const val STATE_PREFS = "omni_backup_state"
    private const val KEY_LAST_EXPORT_UTC = "last_export_utc"
    private const val KEY_NOTICE = "restore_notice"

    /** [needsPin]: the PIN is never in a backup, so a new one has to be chosen before anything else. */
    data class RestoreNotice(
        val restored: List<String>,
        val steps: List<String>,
        val needsPin: Boolean = false,
        val protectAfterPin: Boolean = false
    )

    data class RestoreResult(val authenticatorMustBeSetUpAgain: Boolean, val notice: RestoreNotice)

    fun of(context: Context) = DatabaseBackup(
        context = context,
        databaseName = AppDatabase.DB_NAME,
        open = { name -> AppDatabase.build(context, name) },
        replaceWhileClosed = AppDatabase::replaceWhileClosed
    )

    fun export(context: Context, output: OutputStream, passphrase: CharArray) {
        runBlocking { UsageAccumulator.flush(AppDatabase.getInstance(context).lockDao()) }
        of(context).export(output, passphrase, GuardSettings.toJson(context).toString().toByteArray())
    }

    /** Reads a saved file again. Throws when it could not be restored. */
    fun verify(context: Context, input: InputStream, passphrase: CharArray) {
        of(context).verify(input, passphrase)?.let(::parseSettings)
    }

    fun rememberExport(context: Context, nowUtc: Long = System.currentTimeMillis()) {
        state(context).edit().putLong(KEY_LAST_EXPORT_UTC, nowUtc).apply()
    }

    fun lastExportUtc(context: Context): Long = state(context).getLong(KEY_LAST_EXPORT_UTC, 0L)

    /** Call only after the owner unlocked. Restart the process when this returns. */
    suspend fun restore(
        context: Context,
        input: InputStream,
        passphrase: CharArray,
        canUnwrapSecret: (TotpConfigEntity) -> Boolean = {
            runCatching { TotpEngine.unwrapSecretWithKeystore(it) }.isSuccess
        }
    ): RestoreResult {
        val backup = of(context)
        val copy = input.readBytes()
        // Check first, so that a bad file never releases a lock.
        val settings = backup.verify(copy.inputStream(), passphrase)?.let(::parseSettings)
        // The list of suspended apps is about to be replaced, so undo the suspensions while it is still known.
        GameLockoutCoordinator.releaseAllLocks(context)
        var secretLost = false
        val dao = AppDatabase.getInstance(context).lockDao()
        // A file from last week must not bring back an authenticator or recovery codes that were replaced or used since.
        val ownAuthenticator = dao.getTotpConfig()?.takeIf { it.enabled && canUnwrapSecret(it) }
        val ownCodes = dao.getAllRecoveryCodes().takeIf { codes ->
            (ownAuthenticator != null || ParentCommandEngine.hasLocalParentPin(context)) && codes.isNotEmpty() &&
                // Nobody has written these down yet, and they are gone when the process ends below.
                OwnerSetupSecrets.recoveryCodes.value.isEmpty()
        }
        backup.restore(copy.inputStream(), passphrase) { db ->
            runBlocking {
                // The time since the backup is not a time without OmniGuard, and it may be of another phone.
                db.lockDao().deleteTimer(CountedUntil.ROW_KEY)
                if (ownCodes != null) db.lockDao().replaceRecoveryCodes(ownCodes)
                if (ownAuthenticator != null) {
                    db.lockDao().upsertTotpConfig(ownAuthenticator)
                    return@runBlocking
                }
                val config = db.lockDao().getTotpConfig()
                if (config != null && config.enabled && !canUnwrapSecret(config)) {
                    // The secret was encrypted by another phone's Keystore, so no code would ever match here.
                    db.lockDao().upsertTotpConfig(config.copy(enabled = false))
                    secretLost = true
                }
            }
        }
        UsageAccumulator.clear()
        val locked = OwnerAuth.isCredentialConfigured(context, AppDatabase.getInstance(context).lockDao())
        val notice = applySettings(context, settings, secretLost, needsPin = !locked)
        saveNotice(context, notice)
        return RestoreResult(secretLost, notice)
    }

    private fun parseSettings(bytes: ByteArray): JSONObject = try {
        JSONObject(String(bytes, Charsets.UTF_8))
    } catch (e: JSONException) {
        throw DatabaseBackup.RejectedException("The settings in this backup are damaged.", e)
    }

    private fun applySettings(context: Context, settings: JSONObject?, secretLost: Boolean, needsPin: Boolean): RestoreNotice {
        val restored = mutableListOf("Limits, limited apps, extra time and history")
        val steps = mutableListOf<String>()
        val applied = settings?.let { GuardSettings.apply(context, it) }
        val protect = applied?.selfProtection == true
        if (applied == null) {
            steps += "This backup is from an older version and has no switches in it. Check Night Quiet, Study time, " +
                "web blocking, Shorts, Shared Phone Mode and protection."
        } else {
            restored += applied.labels
            if (applied.sinkholeNeedsConsent) steps += "Turn on the web filter again under Apps. Android asks for it once."
            if (applied.wasPaired && ParentCommandEngine.getPairedSecretBase32(context) == null) {
                steps += "Pair the two phones again. Pairing is not part of a backup."
            }
        }
        if (secretLost) steps += "Set up the authenticator again in Guard."
        // Without a PIN or code nobody could turn the protection off, so it waits for the new PIN.
        if (protect && !needsPin) SelfProtection.setEnabled(context, true)
        if (protect) steps += "Turn on device admin and the accessibility service if Guard still asks for them."
        steps += "Follow the Setup card in Guard. Android's permissions are not part of a backup."
        return RestoreNotice(restored, steps, needsPin, protect && needsPin)
    }

    /** The last step of a restore on a new installation. Returns false when the PIN is not usable. */
    suspend fun finishWithNewPin(context: Context, dao: LockDao, pin: String): Boolean {
        val notice = notice(context) ?: return false
        if (!notice.needsPin || !ParentCommandEngine.setLocalParentPin(context, pin)) return false
        OwnerSession.open()
        OwnerSetupSecrets.ensureRecoveryCodes(dao)
        if (notice.protectAfterPin) {
            SelfProtection.setEnabled(context, true)
            SelfProtection.reconcile(context, dao)
        }
        saveNotice(context, notice.copy(needsPin = false, protectAfterPin = false))
        return true
    }

    /** True while a restored phone has no PIN yet. */
    fun isWaitingForPin(context: Context): Boolean =
        notice(context)?.needsPin == true && !ParentCommandEngine.hasLocalParentPin(context)

    fun dismissNotice(context: Context) {
        state(context).edit().remove(KEY_NOTICE).apply()
    }

    fun notice(context: Context): RestoreNotice? = state(context).getString(KEY_NOTICE, null)?.let { text ->
        runCatching {
            val json = JSONObject(text)
            RestoreNotice(
                json.getJSONArray("restored").strings(), json.getJSONArray("steps").strings(),
                json.optBoolean("needsPin"), json.optBoolean("protectAfterPin")
            )
        }.getOrNull()
    }

    /** Written at once, because the process ends right after a restore. */
    private fun saveNotice(context: Context, notice: RestoreNotice) {
        val json = JSONObject().put("restored", JSONArray(notice.restored)).put("steps", JSONArray(notice.steps))
            .put("needsPin", notice.needsPin).put("protectAfterPin", notice.protectAfterPin)
        state(context).edit().putString(KEY_NOTICE, json.toString()).commit()
    }

    private fun state(context: Context) = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
}

internal fun JSONArray.strings(): List<String> = (0 until length()).map(::getString)

/**
 * The choices that live outside the database. Only what is listed here goes into a backup. The PIN, the
 * authenticator, the pairing with its counters and this phone's identity stay out on purpose.
 */
internal object GuardSettings {
    private enum class Kind { FLAG, NUMBER, SET }

    private class Setting(val file: String, val key: String, val kind: Kind = Kind.FLAG, val range: IntRange = 0..0)

    private const val LOCK_STATE = "omnimonitor_lock_state"
    private const val FIREWALL = "omni_firewall_config"
    private const val SHARED = "omnimonitor_adult_session"
    private const val PROTECTION = "omni_self_protection"
    private const val DAY_LAST_MINUTE = 24 * 60 - 1

    private val COPIED = listOf(
        Setting(LOCK_STATE, "sleep_start_min", Kind.NUMBER, 0..DAY_LAST_MINUTE),
        Setting(LOCK_STATE, "sleep_end_min", Kind.NUMBER, 0..DAY_LAST_MINUTE),
        Setting(LOCK_STATE, "sleep_enabled"),
        Setting(LOCK_STATE, "study_enabled"),
        Setting(LOCK_STATE, "mindful_pause_enabled"),
        Setting("omnimonitor_lock_sync", "count_only_packages", Kind.SET),
        Setting(PROTECTION, SelfProtection.KEY_SETTINGS_PIN),
        Setting("omni_url_watcher_prefs", "block_youtube_shorts"),
        Setting(FIREWALL, "gaming_pack"),
        Setting(FIREWALL, "dns_mode"),
        Setting(FIREWALL, "block_trackers"),
        Setting("omni_daily_wrapup", "daily_wrapup_enabled"),
        Setting("omni_launch_prompt", "launch_time_prompt_enabled"),
        Setting("omni_child_space", "wind_down_min", Kind.NUMBER, 0..60),
        Setting("omnimonitor_guard_idle_pause", "idle_pause_enabled"),
        Setting("omniguard_parent_mode", "child_shares_fingerprint"),
        Setting("omniguard_ota_prefs", "auto_update_enabled"),
        Setting(SHARED, "shared_phone_mode_enabled")
    )

    /** These take effect only after a step on this phone, so they are read but never copied as they are. */
    private val NEEDS_A_STEP = listOf(Setting(FIREWALL, "enabled"), Setting(PROTECTION, "enabled"))

    class Applied(
        val labels: List<String>, val selfProtection: Boolean, val sinkholeNeedsConsent: Boolean, val wasPaired: Boolean
    )

    fun toJson(context: Context): JSONObject {
        val files = JSONObject()
        for (setting in COPIED + NEEDS_A_STEP) {
            // A missing value means the default, and stays missing so that it is the default after a restore as well.
            val value = prefs(context, setting).all[setting.key] ?: continue
            val file = files.optJSONObject(setting.file) ?: JSONObject().also { files.put(setting.file, it) }
            file.put(setting.key, if (value is Set<*>) JSONArray(value.map { it.toString() }.sorted()) else value)
        }
        return JSONObject().put("version", 1).put("prefs", files)
            .put("paired", ParentCommandEngine.getRole(context) != DeviceRole.STANDALONE)
    }

    fun apply(context: Context, json: JSONObject): Applied {
        val files = json.optJSONObject("prefs") ?: JSONObject()
        fun flag(file: String, key: String, default: Boolean = false) = files.optJSONObject(file)?.opt(key) as? Boolean ?: default
        for ((_, settings) in COPIED.groupBy { it.file }) {
            val edit = prefs(context, settings.first()).edit()
            for (setting in settings) {
                val value = files.optJSONObject(setting.file)?.opt(setting.key)
                when {
                    setting.kind == Kind.FLAG && value is Boolean -> edit.putBoolean(setting.key, value)
                    setting.kind == Kind.NUMBER && value is Int -> edit.putInt(setting.key, value.coerceIn(setting.range))
                    setting.kind == Kind.SET && value is JSONArray -> edit.putStringSet(setting.key, value.strings().toSet())
                    else -> edit.remove(setting.key)
                }
            }
            // Written at once, because the process ends right after a restore.
            edit.commit()
        }
        val sinkholeOn = flag(FIREWALL, "enabled") && flag(FIREWALL, "dns_mode")
        val vpnAllowed = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
        prefs(context, NEEDS_A_STEP.first()).edit().putBoolean("enabled", sinkholeOn && vpnAllowed).commit()
        GuardZone.forget(context)
        GameLockoutCoordinator.loadPersistedState(context)
        UrlBarGamingWatcher.loadShortsBlockingPref(context)

        fun state(on: Boolean) = if (on) "on" else "off"
        val shared = files.optJSONObject(SHARED)?.opt("shared_phone_mode_enabled") as? Boolean
        val labels = listOfNotNull(
            "${GameLockoutCoordinator.sleepSchedule.name}: ${state(GameLockoutCoordinator.sleepSchedule.enabled)}",
            "${GameLockoutCoordinator.studySchedule.name}: ${state(GameLockoutCoordinator.studySchedule.enabled)}",
            "Web game blocking: ${state(flag(FIREWALL, "gaming_pack"))}",
            "YouTube Shorts blocking: ${state(UrlBarGamingWatcher.blockYoutubeShortsEnabled)}",
            shared?.let { "Shared Phone Mode: ${state(it)}" },
            "Time notices, count-only apps and the other switches"
        )
        return Applied(labels, flag(PROTECTION, "enabled"), sinkholeOn && !vpnAllowed, json.optBoolean("paired"))
    }

    private fun prefs(context: Context, setting: Setting) = context.getSharedPreferences(setting.file, Context.MODE_PRIVATE)
}

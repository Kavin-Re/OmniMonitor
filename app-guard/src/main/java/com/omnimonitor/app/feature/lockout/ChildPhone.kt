package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity

/**
 * Names the phone that sent a report. Several children can share one pairing, so the pair ID alone does not tell them
 * apart. The tag is part of the signed pair ID field, so the token keeps its seven fields: an older parent still
 * verifies it with the shared secret, and a report from an older child simply has no tag.
 */
data class ChildPhone(val pairId: String, val tag: String) {
    /** The key of this phone in the list of paired phones. */
    val peerId: String get() = if (tag.isEmpty()) pairId else "$pairId$SEPARATOR$tag"
    val label: String get() = labelOf(tag)

    companion object {
        private const val SEPARATOR = "-dev-"
        private const val MAX_ID_LENGTH = 48
        private val SENDER = Regex("^(.+)$SEPARATOR([0-9a-f]{8})$")

        fun labelOf(tag: String): String = if (tag.isEmpty()) "Paired phone" else "Phone ${tag.take(4).uppercase()}"

        fun senderId(pairId: String, tag: String): String = "$pairId$SEPARATOR$tag".takeIf { it.length <= MAX_ID_LENGTH } ?: pairId

        /** What this phone signs its reports and requests with. */
        fun ownSenderId(context: Context): String =
            senderId(ParentCommandEngine.getPairId(context), ParentCommandEngine.getDeviceTag(context))

        fun of(senderId: String): ChildPhone = SENDER.matchEntire(senderId)?.destructured
            ?.let { (pairId, tag) -> ChildPhone(pairId, tag) } ?: ChildPhone(senderId, "")
    }
}

/** The last thing one child phone reported. */
data class ChildReport(
    val tag: String,
    val usedMinutes: Int,
    val budgetMinutes: Int,
    val isLocked: Boolean,
    val issuedAtUtc: Long,
    val restrictedApps: List<String>,
    /** From version 2 of the report on. Empty for an older app, which also cannot be given a command of its own. */
    val code: String = "",
    val untilUtc: Long = 0L
) {
    val label: String get() = ChildPhone.labelOf(tag)
    val understandsTarget: Boolean get() = tag.isNotEmpty() && code.isNotEmpty()

    /** The same words as on the child's own phone. */
    val summary: String get() {
        val state = GuardStatusCode.statusOf(code, untilUtc, (budgetMinutes - usedMinutes) * 60_000L)?.headline()
            ?: if (isLocked) "Resting" else "Active"
        return "${usedMinutes}m / ${budgetMinutes}m used • $state"
    }

    fun ageMinutes(nowUtcMs: Long): Long = ((nowUtcMs - issuedAtUtc) / 60_000L).coerceAtLeast(0L)
}

/** Keeps the last report of each child phone apart. Reports without a tag stay under the keys used before tags. */
object ChildReports {
    private const val PREFS = "omnimonitor_parent_child"
    private const val TAGS = "reporting_phones"

    /** A replaced phone drops out of the list after this time. */
    private const val SHOWN_FOR_MS = 7 * 24 * 60 * 60_000L

    /** Shorter, because the report without a tag is usually from a phone that has one since its last update. */
    private const val SHOWN_WITHOUT_TAG_FOR_MS = 24 * 60 * 60_000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(name: String, tag: String) = if (tag.isEmpty()) name else "${name}_$tag"

    /** False when this or a newer report of the same phone is known already. */
    fun acceptStatus(context: Context, status: SignedChildStatus): Boolean = accept(context, status, "", 0L)

    fun acceptStatus(context: Context, status: SignedChildStatus2): Boolean =
        accept(context, status.withoutReason(), status.code, status.untilUtc)

    @Synchronized
    private fun accept(context: Context, status: SignedChildStatus, code: String, untilUtc: Long): Boolean {
        val tag = ChildPhone.of(status.pairId).tag
        if (status.issuedAtUtc <= prefs(context).getLong(key("last_stat_utc", tag), 0L)) return false
        prefs(context).edit()
            .putStringSet(TAGS, tags(context) + tag)
            .putInt(key("last_stat_used", tag), status.usedMinutes)
            .putInt(key("last_stat_budget", tag), status.budgetMinutes)
            .putBoolean(key("last_stat_locked", tag), status.isLocked)
            .putLong(key("last_stat_utc", tag), status.issuedAtUtc)
            .putString(key("last_stat_code", tag), code)
            .putLong(key("last_stat_until", tag), untilUtc)
            .apply()
        return true
    }

    @Synchronized
    fun acceptApps(context: Context, apps: SignedRestrictedApps): Boolean {
        val tag = ChildPhone.of(apps.pairId).tag
        if (apps.issuedAtUtc <= prefs(context).getLong(key("last_apps_utc", tag), 0L)) return false
        prefs(context).edit()
            .putStringSet(TAGS, tags(context) + tag)
            .putLong(key("last_apps_utc", tag), apps.issuedAtUtc)
            .putString(key("last_restricted_apps_csv", tag), apps.appsCsv)
            .apply()
        return true
    }

    /** Newest first. */
    fun all(context: Context): List<ChildReport> {
        val p = prefs(context)
        val reports = tags(context).mapNotNull { tag ->
            val statusUtc = p.getLong(key("last_stat_utc", tag), 0L)
            if (statusUtc <= 0L) return@mapNotNull null
            ChildReport(
                tag = tag,
                usedMinutes = p.getInt(key("last_stat_used", tag), 0),
                budgetMinutes = p.getInt(key("last_stat_budget", tag), 60),
                isLocked = p.getBoolean(key("last_stat_locked", tag), false),
                issuedAtUtc = statusUtc,
                restrictedApps = appsOf(context, tag),
                code = p.getString(key("last_stat_code", tag), "").orEmpty(),
                untilUtc = p.getLong(key("last_stat_until", tag), 0L)
            )
        }.sortedByDescending { it.issuedAtUtc }
        val newest = reports.firstOrNull()?.issuedAtUtc ?: return emptyList()
        return reports.filter { newest - it.issuedAtUtc < if (it.tag.isEmpty()) SHOWN_WITHOUT_TAG_FOR_MS else SHOWN_FOR_MS }
    }

    /** App lists of phones that have not sent a status, which happens when only the apps QR was scanned. */
    fun appsWithoutStatus(context: Context): List<String> =
        tags(context).filter { prefs(context).getLong(key("last_stat_utc", it), 0L) <= 0L }.flatMap { appsOf(context, it) }.distinct()

    private fun appsOf(context: Context, tag: String): List<String> {
        val csv = prefs(context).getString(key("last_restricted_apps_csv", tag), null) ?: return emptyList()
        return if (csv == "None") emptyList() else csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun tags(context: Context): Set<String> = prefs(context).getStringSet(TAGS, null).orEmpty() + ""

    internal fun peerRow(phone: ChildPhone, status: SignedChildStatus, fingerprint: String, nowUtc: Long, cycleKey: String) =
        DeviceMeshPeerEntity(
            peerId = phone.peerId,
            displayName = if (phone.tag.isEmpty()) "Paired Phone (${phone.pairId.take(6)})" else phone.label,
            role = DeviceRole.CHILD_MANAGED.name,
            fingerprint = fingerprint,
            lastSeenUtc = nowUtc,
            lastSyncedCycleKey = cycleKey,
            status = "${status.usedMinutes}m / ${status.budgetMinutes}m (${if (status.isLocked) "LOCKED" else "OPEN"})"
        )
}

internal fun SignedChildStatus2.withoutReason() =
    SignedChildStatus(senderId, usedMinutes, allowedMinutes, GuardStatusCode.isLocked(code), issuedAtUtc, "")

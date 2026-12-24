package com.omnimonitor.app.feature.lockout

import android.content.Context
import java.security.MessageDigest

enum class TrustTier(val label: String, val description: String) {
    GUIDED("Guided", "Shared daily cap with gentle 10m/5m wind-down reminders."),
    TRANSITIONAL("Transitional", "Flexible schedule split + Flex Pause banking."),
    AUTONOMOUS("Autonomous", "Self-managed daily budget with monthly check-ins.")
}

data class ExpiringPairingOffer(
    val pairId: String,
    val secretBase32: String,
    val pin6Digit: String,
    val expiresAtUtc: Long,
    val qrPayload: String,
    val certFingerprintSha256: String? = null
)

data class FamilyAgreement(
    val dailyCapMinutes: Int = 60,
    val trustTier: TrustTier = TrustTier.GUIDED,
    val parentPledge: String = "We review limits together instead of silent surprises.",
    val lastReviewedUtc: Long = System.currentTimeMillis(),
    val lastSyncedUtc: Long = 0L
)

/**
 * Section 11 P2 & P3: Expiring 2-minute pairing offers, Ask/Counter/Talk-Later responses,
 * Living Family Agreement, Trust Ladder, freshness readout & monthly check-in prompt.
 */
object FamilyTrustAndPairing {
    private const val PREFS = "omni_family_agreement"
    private const val PAIRING_TTL_MS = 2 * 60_000L
    private const val MONTHLY_MS = 30L * 24 * 3_600_000L

    private fun computePairingPin(pairId: String, secretBase32: String, expires: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$pairId|$secretBase32|$expires".toByteArray(Charsets.UTF_8))
        val num = (((digest[0].toInt() and 0x7F) shl 24) or
            ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or
            (digest[3].toInt() and 0xFF)) % 1_000_000
        return "%06d".format(num)
    }

    fun createExpiringPairingOffer(
        pairId: String,
        secretBase32: String,
        nowUtcMs: Long,
        certFingerprintSha256: String? = null
    ): ExpiringPairingOffer {
        val expires = nowUtcMs + PAIRING_TTL_MS
        val pin = computePairingPin(pairId, secretBase32, expires)
        val fpPart = certFingerprintSha256?.trim()?.lowercase()?.takeIf { it.length == 64 }
        val qr = if (fpPart != null) {
            "OMNI_PAIR1|$pairId|$secretBase32|$expires|$pin|$fpPart"
        } else {
            "OMNI_PAIR1|$pairId|$secretBase32|$expires|$pin"
        }
        return ExpiringPairingOffer(pairId, secretBase32, pin, expires, qr, fpPart)
    }

    fun acceptPairingOffer(qrPayload: String, nowUtcMs: Long): ExpiringPairingOffer? {
        val parts = qrPayload.trim().split("|")
        if ((parts.size != 5 && parts.size != 6) || parts[0] != "OMNI_PAIR1") return null
        val pairId = parts[1]
        val secret = parts[2]
        val expires = parts[3].toLongOrNull() ?: return null
        val pin = parts[4]
        val certFp = parts.getOrNull(5)?.trim()?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        if (parts.size == 6 && certFp == null) return null
        if (pairId.isBlank() || secret.length < 16 || nowUtcMs > expires) return null
        val expectedPin = computePairingPin(pairId, secret, expires)
        if (!MessageDigest.isEqual(expectedPin.toByteArray(), pin.toByteArray())) return null
        return ExpiringPairingOffer(pairId, secret, pin, expires, qrPayload, certFp)
    }

    fun loadAgreement(context: Context): FamilyAgreement {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tierRaw = prefs.getString("trust_tier", TrustTier.GUIDED.name)
        val tier = runCatching { TrustTier.valueOf(tierRaw ?: TrustTier.GUIDED.name) }.getOrDefault(TrustTier.GUIDED)
        return FamilyAgreement(
            dailyCapMinutes = prefs.getInt("daily_cap_min", 60),
            trustTier = tier,
            parentPledge = prefs.getString("parent_pledge", "We review limits together instead of silent surprises.")
                ?: "We review limits together instead of silent surprises.",
            lastReviewedUtc = prefs.getLong("last_reviewed_utc", System.currentTimeMillis()),
            lastSyncedUtc = prefs.getLong("last_synced_utc", 0L)
        )
    }

    fun saveAgreement(context: Context, agreement: FamilyAgreement) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("daily_cap_min", agreement.dailyCapMinutes.coerceIn(0, 1440))
            .putString("trust_tier", agreement.trustTier.name)
            .putString("parent_pledge", agreement.parentPledge.take(160))
            .putLong("last_reviewed_utc", agreement.lastReviewedUtc)
            .putLong("last_synced_utc", agreement.lastSyncedUtc)
            .apply()
    }

    fun formatFreshness(lastSyncedUtc: Long, nowUtcMs: Long): String {
        if (lastSyncedUtc <= 0L) return "Not synced yet — offline token mode ready"
        val deltaSec = ((nowUtcMs - lastSyncedUtc).coerceAtLeast(0L)) / 1000L
        return when {
            deltaSec < 60L -> "Synced just now"
            deltaSec < 3600L -> "Synced ${deltaSec / 60L}m ago"
            deltaSec < 86_400L -> "Synced ${deltaSec / 3600L}h ago"
            else -> "Synced ${deltaSec / 86_400L}d ago"
        }
    }

    fun isMonthlyCheckInDue(lastReviewedUtc: Long, nowUtcMs: Long): Boolean {
        return nowUtcMs - lastReviewedUtc >= MONTHLY_MS
    }
}

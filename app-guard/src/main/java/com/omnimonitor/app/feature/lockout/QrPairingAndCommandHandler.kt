package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockEventEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.omnimonitor.app.core.database.entity.TotpConfigEntity
import com.omnimonitor.app.core.qr.OmniQr

sealed interface QrFamilyOutcome {
    data class Paired(val pairId: String, val secretBase32: String, val message: String) : QrFamilyOutcome
    data class CommandApplied(val message: String) : QrFamilyOutcome
    /** A newer command decided already, so this late one was not applied. */
    data class Superseded(val message: String) : QrFamilyOutcome
    data class ChildRequestReceived(val request: SignedChildRequest) : QrFamilyOutcome
    data class Rejected(val reason: String) : QrFamilyOutcome
}

/**
 * Zero-friction, security-enforced QR & token router for Parent <-> Child setup and live commands.
 */
object QrPairingAndCommandHandler {
    private val oneAtATime = Mutex()
    private const val OWNER_REQUIRED = "Unlock OmniGuard with your PIN or code first, then scan the pairing QR in the app."

    /**
     * [ownerAuthorized] must be true to store a new pairing or TOTP secret. Get it from [OwnerAuth.isAuthorized].
     * Pass false for anything another app or person can trigger: links, the lock screen and sync frames.
     * Signed commands, requests and receipts carry their own proof and do not need it.
     */
    suspend fun handleScannedPayload(
        context: Context,
        dao: LockDao,
        rawPayload: String,
        nowUtcMs: Long,
        ownerAuthorized: Boolean
    ): QrFamilyOutcome = oneAtATime.withLock {
        // The same token can arrive over two connections at once. The second must see the first one's sequence.
        route(context, dao, rawPayload, TrustedTimeClock.codeCheckTime(nowUtcMs), ownerAuthorized)
    }

    private suspend fun route(
        context: Context,
        dao: LockDao,
        rawPayload: String,
        nowUtcMs: Long,
        ownerAuthorized: Boolean
    ): QrFamilyOutcome {
        val trimmed = rawPayload.trim()
        if (trimmed.length > 8192) {
            return QrFamilyOutcome.Rejected("Payload too large.")
        }

        // 1. Expiring 2-minute Pairing Offer (OMNI_PAIR1|...) — single-use nonce consumption
        if (trimmed.startsWith("OMNI_PAIR1|")) {
            if (!ownerAuthorized) return QrFamilyOutcome.Rejected(OWNER_REQUIRED)
            val offer = FamilyTrustAndPairing.acceptPairingOffer(trimmed, nowUtcMs)
                ?: return QrFamilyOutcome.Rejected("Pairing QR expired (>2m) or invalid.")
            val rawSecret = TotpEngine.decodeBase32(offer.secretBase32)
            if (rawSecret.isEmpty()) {
                return QrFamilyOutcome.Rejected("Invalid pairing secret.")
            }
            val offerKey = "${offer.pairId}|${offer.expiresAtUtc}"
            if (ParentCommandEngine.isPairOfferConsumed(context, offerKey)) {
                return QrFamilyOutcome.Rejected("Pairing QR already used — generate a fresh 2-min code.")
            }
            ParentCommandEngine.markPairOfferConsumed(context, offerKey)
            ParentCommandEngine.setPairId(context, offer.pairId)
            ParentCommandEngine.setPeerCertFingerprint(context, offer.certFingerprintSha256)
            ParentCommandEngine.setPairedSecretBase32(context, offer.secretBase32)
            ParentCommandEngine.setPeerSecretBase32(context, offer.pairId, offer.secretBase32)
            ParentCommandEngine.startNewPairing(context)
            runCatching {
                val meshDao = com.omnimonitor.app.core.database.AppDatabase.getInstance(context).meshDao()
                meshDao.upsertPeer(
                    com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity(
                        peerId = offer.pairId,
                        displayName = "Paired Phone (${offer.pairId.take(6)})",
                        role = DeviceRole.CHILD_MANAGED.name,
                        fingerprint = offer.certFingerprintSha256 ?: "",
                        lastSeenUtc = nowUtcMs,
                        lastSyncedCycleKey = null,
                        status = "Paired"
                    )
                )
            }
            // Zero-friction: also initialize Keystore-wrapped TOTP config + recovery codes if not already configured
            val authenticator = useAsAuthenticator(dao, rawSecret, nowUtcMs)
            val agreement = FamilyTrustAndPairing.loadAgreement(context)
            FamilyTrustAndPairing.saveAgreement(context, agreement.copy(lastSyncedUtc = nowUtcMs))
            return QrFamilyOutcome.Paired(
                offer.pairId,
                offer.secretBase32,
                "The phones are paired (${offer.pairId}). " + when (authenticator) {
                    AuthenticatorUse.TURNED_ON -> "Codes from the other phone unlock this one."
                    AuthenticatorUse.ALREADY_SET_UP -> "The authenticator that was set up before stays in use."
                    AuthenticatorUse.NOT_POSSIBLE -> "This phone cannot store an authenticator safely, so use the PIN."
                }
            )
        }

        // 2. Signed Parent Command (OMNI1|... for any phone, OMNI2|... with a target)
        if (ParentCommandEngine.isCommand(trimmed)) {
            val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                ?: return QrFamilyOutcome.Rejected("Pair devices first before applying signed commands.")
            val secretBytes = TotpEngine.decodeBase32(b32)
            val ownTag = ParentCommandEngine.getDeviceTag(context)
            return when (val res = ParentCommandEngine.verifyToken(secretBytes, trimmed, nowUtcMs, Long.MIN_VALUE, ownTag)) {
                is CommandVerifyResult.Rejected -> QrFamilyOutcome.Rejected("Command rejected: ${res.reason}")
                is CommandVerifyResult.Valid -> {
                    val cmd = res.command
                    if (!ParentCommandEngine.isNewSequence(context, cmd.sequence)) {
                        return QrFamilyOutcome.Rejected("Command rejected: REPLAY_REJECTED")
                    }
                    TrustedTimeClock.confirmAtLeast(context, cmd.issuedAtUtc)
                    if (cmd.targetTag != null) ParentCommandEngine.setParentCurrent(context)
                    if (ParentCommandEngine.isSuperseded(context, cmd)) {
                        ParentCommandEngine.acceptSequence(context, cmd.sequence)
                        logEvent(dao, nowUtcMs, cmd.ruleId, "PARENT_COMMAND_SUPERSEDED", "${cmd.type.name} seq=${cmd.sequence}")
                        return QrFamilyOutcome.Superseded("A newer command from the Primary Phone is already in place.")
                    }
                    val msg = applyVerifiedCommand(context, dao, cmd, nowUtcMs)
                    // Last, so a command is repeated rather than lost when the process ends half way.
                    ParentCommandEngine.rememberNewest(context, cmd)
                    ParentCommandEngine.acceptSequence(context, cmd.sequence)
                    ParentCommandEngine.rememberApplied(context, cmd.sequence)
                    logEvent(
                        dao, nowUtcMs, cmd.ruleId, "PARENT_COMMAND_APPLIED",
                        "${cmd.type.name} (${cmd.valueMinutes}m) seq=${cmd.sequence}"
                    )
                    QrFamilyOutcome.CommandApplied(msg)
                }
            }
        }

        // 3. Signed Time Request (OMNI_REQ1|...) — each one is accepted once
        if (trimmed.startsWith("OMNI_REQ1|")) {
            val b32 = ParentCommandEngine.getPairedSecretBase32(context)
                ?: return QrFamilyOutcome.Rejected("Pair devices first to verify time requests.")
            val req = ParentCommandEngine.verifyChildRequest(TotpEngine.decodeBase32(b32), trimmed, nowUtcMs)
                ?: return QrFamilyOutcome.Rejected("Invalid or expired time request QR.")
            if (!ParentCommandEngine.acceptChildRequest(context, req, nowUtcMs)) {
                return QrFamilyOutcome.Rejected("Time request already processed (replay rejected).")
            }
            return QrFamilyOutcome.ChildRequestReceived(req)
        }

        // 3b. Signed Status Receipt (OMNI_STAT1|... or, with the reason, OMNI_STAT2|...)
        if (trimmed.startsWith("OMNI_STAT1|") || trimmed.startsWith("OMNI_STAT2|")) {
            val peerIdHint = trimmed.split('|').getOrNull(1).orEmpty()
            val b32 = ParentCommandEngine.getPairedSecretForPeer(context, peerIdHint)
                ?: return QrFamilyOutcome.Rejected("Pair devices first.")
            val secretBytes = TotpEngine.decodeBase32(b32)
            val current = ParentCommandEngine.verifyChildStatus2(secretBytes, trimmed, nowUtcMs)
            val stat = current?.withoutReason() ?: ParentCommandEngine.verifyChildStatus(secretBytes, trimmed, nowUtcMs)
                ?: return QrFamilyOutcome.Rejected("Invalid status receipt.")
            val isNew = if (current != null) ChildReports.acceptStatus(context, current) else ChildReports.acceptStatus(context, stat)
            if (!isNew) {
                return QrFamilyOutcome.Rejected("Status receipt already processed (replay rejected).")
            }
            runCatching {
                val meshDao = com.omnimonitor.app.core.database.AppDatabase.getInstance(context).meshDao()
                val row = ChildReports.peerRow(
                    // The pairing of now, as before, also when the report was signed for an earlier one.
                    phone = ChildPhone.of(stat.pairId).copy(pairId = ParentCommandEngine.getPairId(context)),
                    status = stat,
                    fingerprint = ParentCommandEngine.getPeerCertFingerprint(context) ?: "",
                    nowUtc = nowUtcMs,
                    cycleKey = java.time.LocalDate.now().toString()
                )
                if (meshDao.getPeer(row.peerId) != null) {
                    meshDao.updatePeerSync(row.peerId, row.lastSeenUtc, row.lastSyncedCycleKey, row.status)
                } else {
                    meshDao.upsertPeer(row)
                }
            }
            return QrFamilyOutcome.CommandApplied("Paired usage updated: ${stat.usedMinutes}m / ${stat.budgetMinutes}m.")
        }

        // 3d. Time during which protection was off on the other phone (OMNI_GAP1|...)
        if (trimmed.startsWith(ParentCommandEngine.GAP_PREFIX)) {
            val b32 = ParentCommandEngine.getPairedSecretForPeer(context, trimmed.split('|').getOrNull(1).orEmpty())
                ?: return QrFamilyOutcome.Rejected("Pair devices first.")
            val gap = ParentCommandEngine.verifyProtectionGap(TotpEngine.decodeBase32(b32), trimmed)
                ?: return QrFamilyOutcome.Rejected("Invalid protection report.")
            val sender = ChildPhone.of(trimmed.split('|').getOrNull(1).orEmpty())
            if (!ParentCommandEngine.acceptProtectionGap(context, gap, sender.tag)) {
                return QrFamilyOutcome.Rejected("Protection report already processed (replay rejected).")
            }
            val who = if (sender.tag.isEmpty() || FamilyCommands.children(context).size < 2) "the paired phone" else sender.label
            ProtectionHeartbeat.logGap(context, gap, who.removePrefix("the "))
            com.omnimonitor.app.core.notifications.OmniAlerts.post(
                context = context,
                tier = com.omnimonitor.app.core.notifications.NotificationTier.P1_ACTION_REQUIRED,
                dedupKey = "peer_gap_${sender.tag}_${gap.toUtc}",
                title = if (gap.webFilterOnly) "The web filter is off on $who" else "${who.replaceFirstChar(Char::uppercase)} was not protected",
                body = gap.describe() + ".",
                targetRoute = "lockout"
            )
            return QrFamilyOutcome.CommandApplied(gap.describe() + " on $who.")
        }

        // 3c. Signed Restricted Apps Snapshot (OMNI_APPS1|...)
        if (trimmed.startsWith("OMNI_APPS1|")) {
            val peerIdHint = trimmed.split('|').getOrNull(1).orEmpty()
            val b32 = ParentCommandEngine.getPairedSecretForPeer(context, peerIdHint)
                ?: return QrFamilyOutcome.Rejected("Pair devices first.")
            val apps = ParentCommandEngine.verifyRestrictedApps(TotpEngine.decodeBase32(b32), trimmed, nowUtcMs)
                ?: return QrFamilyOutcome.Rejected("Invalid restricted apps snapshot.")
            if (!ChildReports.acceptApps(context, apps)) {
                return QrFamilyOutcome.Rejected("Apps snapshot already processed (replay rejected).")
            }
            return QrFamilyOutcome.CommandApplied("Synced restricted apps list.")
        }

        // 4. Standard otpauth://totp/... URI (never overwrite an existing TOTP/paired secret)
        OmniQr.extractTotpSecretFromUri(trimmed)?.let { secret ->
            if (!ownerAuthorized) return QrFamilyOutcome.Rejected(OWNER_REQUIRED)
            if (!usesKnownCodeSettings(trimmed)) {
                return QrFamilyOutcome.Rejected("This kind of code is not supported. OmniGuard needs 6 digits every 30 seconds (SHA1).")
            }
            val rawSecret = TotpEngine.decodeBase32(secret)
            if (rawSecret.size < MIN_SECRET_BYTES) return QrFamilyOutcome.Rejected("The key in this QR code is too short or damaged.")
            return when (useAsAuthenticator(dao, rawSecret, nowUtcMs)) {
                AuthenticatorUse.ALREADY_SET_UP -> QrFamilyOutcome.Rejected(
                    "An authenticator is already set up. To replace it, use Set Up Again in Guard."
                )
                AuthenticatorUse.NOT_POSSIBLE -> QrFamilyOutcome.Rejected("This phone cannot store an authenticator safely. Use the PIN.")
                AuthenticatorUse.TURNED_ON -> {
                    // After a restore the phones may still be paired. Their shared key is not this one.
                    if (ParentCommandEngine.getPairedSecretBase32(context) == null) {
                        ParentCommandEngine.setPairedSecretBase32(context, secret)
                    }
                    QrFamilyOutcome.Paired("TOTP", secret, "The authenticator is set up.")
                }
            }
        }

        return QrFamilyOutcome.Rejected("Unrecognized QR code format.")
    }

    private enum class AuthenticatorUse { TURNED_ON, ALREADY_SET_UP, NOT_POSSIBLE }

    private const val MIN_SECRET_BYTES = 10

    /** Never replaces an authenticator that is on. After a restore on another phone there may be one that is off. */
    private suspend fun useAsAuthenticator(dao: LockDao, secret: ByteArray, nowUtcMs: Long): AuthenticatorUse =
        TotpVerificationService.whileNobodyUnlocks {
            if (dao.getTotpConfig()?.enabled == true) return@whileNobodyUnlocks AuthenticatorUse.ALREADY_SET_UP
            val (encrypted, iv) = runCatching { TotpEngine.wrapSecretAndReadBack(secret) }.getOrNull()
                ?: return@whileNobodyUnlocks AuthenticatorUse.NOT_POSSIBLE
            // Written-down codes stay valid. New ones wait in the console for the owner to save.
            OwnerSetupSecrets.ensureRecoveryCodes(dao)
            dao.upsertTotpConfig(
                TotpConfigEntity(1, true, true, "SHA1", 6, 30, TotpEngine.KEYSTORE_ALIAS, encrypted, iv, -1L, 0, 0L, nowUtcMs)
            )
            AuthenticatorUse.TURNED_ON
        }

    private fun usesKnownCodeSettings(otpUri: String): Boolean = runCatching {
        val uri = android.net.Uri.parse(otpUri)
        uri.host.equals("totp", ignoreCase = true) &&
            (uri.getQueryParameter("algorithm") ?: "SHA1").uppercase() in setOf("SHA1", "HMACSHA1") &&
            (uri.getQueryParameter("digits") ?: "6") == "6" && (uri.getQueryParameter("period") ?: "30") == "30"
    }.getOrDefault(false)

    private suspend fun logEvent(dao: LockDao, nowUtcMs: Long, ruleId: String, type: String, detail: String) {
        dao.insertLockEvent(
            LockEventEntity(
                timestampUtc = nowUtcMs, elapsedRealtimeMs = android.os.SystemClock.elapsedRealtime(), bootId = "runtime",
                ruleId = ruleId, packageName = null, userSerial = null, eventType = type, detail = detail, metadataJson = null
            )
        )
    }

    private suspend fun applyVerifiedCommand(
        context: Context,
        dao: LockDao,
        cmd: SignedParentCommand,
        nowUtcMs: Long
    ): String {
        val rule = dao.getRule(cmd.ruleId) ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
        return when (cmd.type) {
            ParentCommandType.LOCK_NOW -> {
                GrantsLedger.lockNow(context, rule, cmd.valueMinutes, nowUtcMs, "parent")
                if (!rule.enabled) dao.upsertRule(rule.copy(enabled = true, updatedAtUtc = nowUtcMs))
                GameLockoutCoordinator.startEnforcementService(context)
                if (cmd.valueMinutes > 0) "Locked by Parent for ${cmd.valueMinutes}m." else "Locked by Parent until the daily reset."
            }
            ParentCommandType.GRANT_PASS -> {
                val pass = TimedPassAndFriction.createTimedPass(rule.ruleId, cmd.valueMinutes, nowUtcMs, "parent_qr")
                GrantsLedger.startPass(context, pass)
                GameLockoutCoordinator.releaseAllLocks(context)
                "Granted +${(pass.expiresAtUtc - pass.startedAtUtc) / 60_000L}m pass by Parent."
            }
            ParentCommandType.SET_BUDGET -> {
                // A late budget is still wanted, but it does not end a lock or a pause that came after it.
                val stateIsNewer = listOf(ParentCommandType.LOCK_NOW, ParentCommandType.UNLOCK_ALL)
                    .any { ParentCommandEngine.newestSequence(context, it, cmd.ruleId) > cmd.sequence }
                if (!stateIsNewer) GrantsLedger.endLockNow(context, rule.ruleId)
                dao.upsertRule(
                    rule.copy(
                        dailyBudgetMs = cmd.valueMinutes * 60_000L, weekendOnly = false,
                        enabled = if (stateIsNewer) rule.enabled else true, updatedAtUtc = nowUtcMs
                    )
                )
                GameLockoutCoordinator.startEnforcementService(context)
                "Daily budget updated to ${cmd.valueMinutes}m."
            }
            ParentCommandType.UNLOCK_ALL -> {
                GrantsLedger.endLockNow(context, rule.ruleId)
                dao.upsertRule(rule.copy(enabled = false, updatedAtUtc = nowUtcMs))
                GameLockoutCoordinator.releaseAllLocks(context)
                "Focus guard paused by Parent."
            }
            ParentCommandType.SET_HOLIDAY_GRACE -> {
                GrantsLedger.setHolidayGrace(context, rule, cmd.valueMinutes, nowUtcMs, "parent")
                if (cmd.valueMinutes > 0) "Holiday Grace (+${cmd.valueMinutes}m a day) enabled for ${GrantsLedger.HOLIDAY_GRACE_DAYS} days." else "Holiday Grace turned off."
            }
            ParentCommandType.RELEASE_DEVICE_OWNER -> {
                val ok = DeviceOwnerEnforcer.isDeviceOwner(context) &&
                    SelfProtection.release(context, giveUpAdmin = cmd.valueMinutes == 1)
                if (ok) "Device Owner protections released." else "Device Owner is not active, or an app could not be unsuspended."
            }
            ParentCommandType.START_GUEST_VISIT -> {
                GuestVisitManager.startGuestVisit(context, dao, cmd.valueMinutes, nowUtcMs)
                "Guest Visit started (${cmd.valueMinutes}m)."
            }
            ParentCommandType.END_GUEST_VISIT -> {
                GuestVisitManager.endGuestVisit(context, dao)
                "Guest Visit ended."
            }
            ParentCommandType.SET_ROLE_CHILD -> {
                ParentCommandEngine.setRole(context, DeviceRole.CHILD_MANAGED)
                GameLockoutCoordinator.activateChildProtectionDefaults(context)
                GameLockoutCoordinator.startEnforcementService(context)
                "Switched to Personal (Child) mode by Primary Phone."
            }
            ParentCommandType.OTA_UPDATE -> {
                // The command carries no address or checksum, so there is nothing to install from.
                "This version cannot update itself. Install the new version by hand."
            }
        }
    }
}

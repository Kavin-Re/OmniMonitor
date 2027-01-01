package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Everything waiting to go to the paired phone, over whichever of Wi-Fi, Bluetooth or relay gets there first.
 * A token leaves the queue only when the other phone confirmed that very token, or when it has expired.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object FamilyOutbox {
    const val ACK_PREFIX = "OMNI_ACK1|"
    private const val FROM = "from="
    const val APPLIED = 'A'
    const val REFUSED = 'R'
    const val SUPERSEDED = 'S'
    private val NEWEST_ONLY = setOf(MeshOutboxEntity.KIND_STATUS, MeshOutboxEntity.KIND_OLD_STATUS, MeshOutboxEntity.KIND_APPS)
    private const val LAST_RESORT_LIFETIME_MS = 24 * 60 * 60_000L

    // One thread, so a sync that starts right after enqueue already sees the new token.
    private val queue = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + queue)

    private fun dao(context: Context) = AppDatabase.getInstance(context).meshDao()

    fun tokenId(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.trim().toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** Queues a token and starts a sync at once. For buttons. */
    fun send(context: Context, token: String, targets: List<String>? = null): Job {
        val app = context.applicationContext
        return scope.launch {
            enqueue(app, token, targets = targets)
            WifiP2pSyncManager.triggerImmediateFlush(app)
        }
    }

    /** [targets]: the phones that each have to confirm it. Without them, any phone of this pairing may. */
    suspend fun enqueue(
        context: Context, token: String, nowUtc: Long = TrustedTimeClock.now(context = context).trustedUtcMs,
        targets: List<String>? = null
    ) {
        withContext(queue) {
            val clean = token.trim()
            val kind = kindOf(clean)
            // Only the newest status and app list matter. Commands and requests are never replaced or dropped.
            if (kind in NEWEST_ONLY) dao(context).deleteKind(kind)
            for (target in targets ?: listOf(ParentCommandEngine.getPairId(context))) dao(context).insertOutbox(
                MeshOutboxEntity(
                    tokenId = tokenId(clean),
                    targetPeerId = target,
                    kind = kind,
                    payload = clean,
                    createdAtUtc = nowUtc,
                    expiresAtUtc = expiryOf(clean) ?: (nowUtc + LAST_RESORT_LIFETIME_MS)
                )
            )
        }
        // Separate from the queue's thread, so a slow relay does not hold up a sync on the local network.
        CoroutineScope(Dispatchers.IO).launch { pushToRelay(context.applicationContext) }
    }

    /** What to put into the next frame: the receipts owed to the other phone, then the oldest tokens. */
    suspend fun nextFrame(context: Context, nowUtc: Long): List<String> = withContext(queue) {
        val owed = dao(context).getKind(MeshOutboxEntity.KIND_ACK)
        // Also without anything to confirm: an answer without receipts would count as "all arrived", see onReply.
        val isChild = ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED
        val receipts = if (owed.isNotEmpty() || isChild) receiptLine(context, owed.map { it.payload }) else null
        if (owed.isNotEmpty()) dao(context).deleteKind(MeshOutboxEntity.KIND_ACK)
        var bytes = 256 + (receipts?.length ?: 0)
        val pairId = ParentCommandEngine.getPairId(context)
        val tokens = dao(context).getPendingOutbox(nowUtc)
            .filter { ChildPhone.of(it.targetPeerId).pairId == pairId } // Tokens for a phone paired earlier are signed with the old secret.
            .map { it.payload }
            .distinct()
            .take(P2pSyncProtocol.MAX_TOKENS - 1)
            .takeWhile { token ->
                bytes += token.length + 1
                bytes <= P2pSyncProtocol.MAX_FRAME_BYTES
            }
        listOfNotNull(receipts) + tokens
    }

    /**
     * Versions before receipts existed never send any. Their authenticated reply is then the only sign that
     * the tokens of [sent] arrived, so call this with exactly what was sent and what came back.
     */
    suspend fun onReply(context: Context, sent: List<String>, reply: List<String>) = withContext(queue) {
        if (reply.any { it.startsWith(ACK_PREFIX) }) return@withContext
        val pairId = ParentCommandEngine.getPairId(context)
        for (token in sent) dao(context).setStatusIfOpen(tokenId(token), pairId, MeshOutboxEntity.DELIVERED)
    }

    /** The sender's tag has no colon, so versions that do not know it skip it. */
    private fun receiptLine(context: Context, entries: List<String>): String =
        ACK_PREFIX + (entries + (FROM + ParentCommandEngine.getDeviceTag(context))).joinToString(",")

    /** Remembers to tell the other phone what happened to [token]. [result] is [APPLIED], [REFUSED] or [SUPERSEDED]. */
    suspend fun oweReceipt(context: Context, token: String, result: Char, nowUtc: Long) = withContext(queue) {
        val payload = "${tokenId(token)}:$result"
        dao(context).insertOutbox(
            MeshOutboxEntity(
                tokenId = "ack:" + tokenId(token), targetPeerId = "", kind = MeshOutboxEntity.KIND_ACK, payload = payload,
                createdAtUtc = nowUtc, expiresAtUtc = nowUtc + LAST_RESORT_LIFETIME_MS
            )
        )
    }

    suspend fun onReceipts(context: Context, token: String) = withContext(queue) {
        val entries = token.removePrefix(ACK_PREFIX).split(',').map { it.trim() }
        val pairId = ParentCommandEngine.getPairId(context)
        val sender = entries.firstOrNull { it.startsWith(FROM) }?.let { ChildPhone(pairId, it.removePrefix(FROM)).peerId }
        if (sender != null && ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED) ParentCommandEngine.setParentCurrent(context)
        entries.forEach { entry ->
            val (id, result) = entry.split(':').takeIf { it.size == 2 } ?: return@forEach
            val status = when (result.singleOrNull()) {
                APPLIED -> MeshOutboxEntity.APPLIED
                SUPERSEDED -> MeshOutboxEntity.SUPERSEDED
                else -> MeshOutboxEntity.REFUSED
            }
            val ownRow = sender != null && dao(context).setStatus(id, sender, status) > 0
            if (!ownRow) dao(context).setStatus(id, pairId, status)
        }
    }

    /** Sends whatever the relay has not got yet. Called again on every poll, so an offline moment loses nothing. */
    suspend fun pushToRelay(context: Context): RelayResult {
        if (!RemoteRelayClient.isEnabled(context)) return RelayResult.Off
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val rows = withContext(queue) { dao(context).getNotRelayed(nowUtc) }
        for (row in rows.distinctBy { it.tokenId }) {
            val text = if (row.kind == MeshOutboxEntity.KIND_ACK) receiptLine(context, listOf(row.payload)) else row.payload
            val result = RemoteRelayClient.pushToken(context, text)
            if (result !is RelayResult.Done) return result
            withContext(queue) { dao(context).markRelayed(row.tokenId) }
        }
        return RelayResult.Done(emptyList())
    }

    suspend fun prune(context: Context, cutoffUtc: Long) = withContext(queue) { dao(context).pruneOutbox(cutoffUtc) }

    private fun kindOf(token: String): String = when {
        ParentCommandEngine.isCommand(token) -> MeshOutboxEntity.KIND_COMMAND
        token.startsWith("OMNI_REQ1|") -> MeshOutboxEntity.KIND_REQUEST
        token.startsWith("OMNI_STAT2|") -> MeshOutboxEntity.KIND_STATUS
        token.startsWith("OMNI_STAT1|") -> MeshOutboxEntity.KIND_OLD_STATUS
        token.startsWith("OMNI_APPS1|") -> MeshOutboxEntity.KIND_APPS
        else -> MeshOutboxEntity.KIND_OTHER
    }

    private fun expiryOf(token: String): Long? =
        if (ParentCommandEngine.isCommand(token)) token.split('|').getOrNull(6)?.toLongOrNull() else null
}

/** The one way in for tokens from Wi-Fi, Bluetooth and the relay. Nothing here counts as an unlocked owner. */
object FamilyInbox {
    /** Returns a line for the user, or null when there is nothing to say. */
    suspend fun receive(context: Context, token: String): String? {
        if (token.startsWith(FamilyOutbox.ACK_PREFIX)) {
            FamilyOutbox.onReceipts(context, token)
            return null
        }
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val outcome = QrPairingAndCommandHandler.handleScannedPayload(
            context, AppDatabase.getInstance(context).lockDao(), token, nowUtc, ownerAuthorized = false
        )
        // The sender repeats a token until it hears back, so a repeat is normal and gets the same answer again.
        val result = when {
            outcome is QrFamilyOutcome.Superseded -> FamilyOutbox.SUPERSEDED
            outcome !is QrFamilyOutcome.Rejected -> FamilyOutbox.APPLIED
            // Each phone answers only for what was meant for it.
            outcome.reason.contains(ParentCommandEngine.OTHER_PHONE) -> return null
            !outcome.reason.contains("replay", ignoreCase = true) -> FamilyOutbox.REFUSED
            !ParentCommandEngine.isCommand(token) ||
                ParentCommandEngine.wasApplied(context, token.split('|')[4].toLongOrNull() ?: -1L) -> FamilyOutbox.APPLIED
            ParentCommandEngine.isInWindow(context, token.split('|')[4].toLongOrNull() ?: Long.MIN_VALUE) -> FamilyOutbox.SUPERSEDED
            else -> FamilyOutbox.REFUSED
        }
        FamilyOutbox.oweReceipt(context, token, result, nowUtc)
        return when (outcome) {
            is QrFamilyOutcome.CommandApplied -> outcome.message
            is QrFamilyOutcome.ChildRequestReceived -> {
                ParentCommandEngine.savePendingChildRequest(context, outcome.request)
                OmniNotificationRouter.postTimeRequestWithActions(
                    context = context,
                    sequence = outcome.request.sequence,
                    requestedMinutes = outcome.request.requestedMinutes,
                    reason = outcome.request.reason,
                    peerId = outcome.request.pairId,
                    issuedAtUtc = outcome.request.issuedAtUtc,
                    sender = ChildPhone.of(outcome.request.pairId).label.takeIf { FamilyCommands.children(context).size > 1 }
                )
                "Time request: +${outcome.request.requestedMinutes}m (${outcome.request.reason})"
            }
            else -> null
        }
    }

    private val relayedBefore = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 500
    }

    /** Fetches from the relay and sends what is waiting for it. */
    suspend fun syncWithRelay(context: Context): RelayResult {
        val polled = RemoteRelayClient.pollTokens(context)
        if (polled !is RelayResult.Done) return polled
        receiveFromRelay(context, polled.tokens)
        return FamilyOutbox.pushToRelay(context)
    }

    internal suspend fun receiveFromRelay(context: Context, tokens: List<String>) {
        for (token in tokens) {
            // The relay keeps messages for hours and returns all of them every time.
            val isNew = synchronized(relayedBefore) { relayedBefore.put(FamilyOutbox.tokenId(token), Unit) == null }
            if (isNew) runCatching { receive(context, token) }
        }
    }
}

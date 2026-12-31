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
    private const val LAST_RESORT_LIFETIME_MS = 24 * 60 * 60_000L

    // One thread, so a sync that starts right after enqueue already sees the new token.
    private val queue = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + queue)

    private fun dao(context: Context) = AppDatabase.getInstance(context).meshDao()

    fun tokenId(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.trim().toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** Queues a token and starts a sync at once. For buttons. */
    fun send(context: Context, token: String): Job {
        val app = context.applicationContext
        return scope.launch {
            enqueue(app, token)
            WifiP2pSyncManager.triggerImmediateFlush(app)
        }
    }

    suspend fun enqueue(context: Context, token: String, nowUtc: Long = TrustedTimeClock.now(context = context).trustedUtcMs) {
        withContext(queue) {
            val clean = token.trim()
            val kind = kindOf(clean)
            // Only the newest status and app list matter. Commands and requests are never replaced or dropped.
            if (kind == MeshOutboxEntity.KIND_STATUS || kind == MeshOutboxEntity.KIND_APPS) dao(context).deleteKind(kind)
            dao(context).insertOutbox(
                MeshOutboxEntity(
                    tokenId = tokenId(clean),
                    targetPeerId = ParentCommandEngine.getPairId(context),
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
        val receipts = owed.takeIf { it.isNotEmpty() }?.let { rows -> ACK_PREFIX + rows.joinToString(",") { it.payload } }
        if (owed.isNotEmpty()) dao(context).deleteKind(MeshOutboxEntity.KIND_ACK)
        var bytes = 256 + (receipts?.length ?: 0)
        val pairId = ParentCommandEngine.getPairId(context)
        val tokens = dao(context).getPendingOutbox(nowUtc)
            .filter { it.targetPeerId == pairId } // Tokens for a phone paired earlier are signed with the old secret.
            .take(P2pSyncProtocol.MAX_TOKENS - 1)
            .map { it.payload }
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
        for (token in sent) dao(context).setStatusIfOpen(tokenId(token), MeshOutboxEntity.DELIVERED)
    }

    /** Remembers to tell the other phone what happened to [token]. */
    suspend fun oweReceipt(context: Context, token: String, applied: Boolean, nowUtc: Long) = withContext(queue) {
        val payload = tokenId(token) + if (applied) ":A" else ":R"
        dao(context).insertOutbox(
            MeshOutboxEntity(
                tokenId = "ack:" + tokenId(token), targetPeerId = "", kind = MeshOutboxEntity.KIND_ACK, payload = payload,
                createdAtUtc = nowUtc, expiresAtUtc = nowUtc + LAST_RESORT_LIFETIME_MS
            )
        )
    }

    suspend fun onReceipts(context: Context, token: String) = withContext(queue) {
        token.removePrefix(ACK_PREFIX).split(',').forEach { entry ->
            val (id, result) = entry.trim().split(':').takeIf { it.size == 2 } ?: return@forEach
            val status = if (result == "A") MeshOutboxEntity.APPLIED else MeshOutboxEntity.REFUSED
            dao(context).setStatus(id, status)
        }
    }

    /** Sends whatever the relay has not got yet. Called again on every poll, so an offline moment loses nothing. */
    suspend fun pushToRelay(context: Context) {
        if (!RemoteRelayClient.isEnabled(context)) return
        val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
        val rows = withContext(queue) { dao(context).getNotRelayed(nowUtc) }
        for (row in rows) {
            val text = if (row.kind == MeshOutboxEntity.KIND_ACK) ACK_PREFIX + row.payload else row.payload
            if (!RemoteRelayClient.pushToken(context, text)) return
            withContext(queue) { dao(context).markRelayed(row.tokenId) }
        }
    }

    suspend fun prune(context: Context, cutoffUtc: Long) = withContext(queue) { dao(context).pruneOutbox(cutoffUtc) }

    private fun kindOf(token: String): String = when {
        token.startsWith("OMNI1|") -> MeshOutboxEntity.KIND_COMMAND
        token.startsWith("OMNI_REQ1|") -> MeshOutboxEntity.KIND_REQUEST
        token.startsWith("OMNI_STAT1|") -> MeshOutboxEntity.KIND_STATUS
        token.startsWith("OMNI_APPS1|") -> MeshOutboxEntity.KIND_APPS
        else -> MeshOutboxEntity.KIND_OTHER
    }

    private fun expiryOf(token: String): Long? =
        if (token.startsWith("OMNI1|")) token.split('|').getOrNull(6)?.toLongOrNull() else null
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
        val applied = outcome !is QrFamilyOutcome.Rejected || (
            outcome.reason.contains("replay", ignoreCase = true) &&
                (!token.startsWith("OMNI1|") || ParentCommandEngine.wasApplied(context, token.split('|')[4].toLongOrNull() ?: -1L))
            )
        FamilyOutbox.oweReceipt(context, token, applied, nowUtc)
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
                    issuedAtUtc = outcome.request.issuedAtUtc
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
    suspend fun syncWithRelay(context: Context) {
        for (token in RemoteRelayClient.pollTokens(context)) {
            // The relay keeps messages for hours and returns all of them every time.
            val isNew = synchronized(relayedBefore) { relayedBefore.put(FamilyOutbox.tokenId(token), Unit) == null }
            if (isNew) runCatching { receive(context, token) }
        }
        FamilyOutbox.pushToRelay(context)
    }
}

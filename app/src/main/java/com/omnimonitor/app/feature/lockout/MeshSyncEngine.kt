package com.omnimonitor.app.feature.lockout

data class MeshProbeRequest(
    val pairId: String,
    val senderId: String,
    val timestampUtc: Long
)

data class MeshProbeResponse(
    val pairId: String,
    val senderId: String,
    val cycleKey: String,
    val usedMs: Long,
    val timestampUtc: Long
)

object MeshSyncEngine {
    /**
     * Monotonic CRDT max-register merge for pooled usage across paired devices.
     */
    fun mergePoolUsageMax(localUsedMs: Long, remoteUsedMs: Long): Long =
        maxOf(localUsedMs.coerceAtLeast(0L), remoteUsedMs.coerceAtLeast(0L))

    fun buildProbeRequest(pairId: String, senderId: String, timestampUtc: Long): String {
        val cleanPair = pairId.replace("|", "")
        val cleanSender = senderId.replace("|", "")
        return "OMNI_PROBE_REQ1|$cleanPair|$cleanSender|$timestampUtc"
    }

    fun parseProbeRequest(payload: String): MeshProbeRequest? {
        val parts = payload.trim().split("|")
        if (parts.size != 4 || parts[0] != "OMNI_PROBE_REQ1") return null
        val ts = parts[3].toLongOrNull() ?: return null
        return MeshProbeRequest(parts[1], parts[2], ts)
    }

    fun buildProbeResponse(
        pairId: String,
        senderId: String,
        cycleKey: String,
        usedMs: Long,
        timestampUtc: Long
    ): String {
        val cleanPair = pairId.replace("|", "")
        val cleanSender = senderId.replace("|", "")
        val cleanCycle = cycleKey.replace("|", "")
        return "OMNI_PROBE_RESP1|$cleanPair|$cleanSender|$cleanCycle|${usedMs.coerceAtLeast(0L)}|$timestampUtc"
    }

    fun parseProbeResponse(payload: String): MeshProbeResponse? {
        val parts = payload.trim().split("|")
        if (parts.size != 6 || parts[0] != "OMNI_PROBE_RESP1") return null
        val usedMs = parts[4].toLongOrNull() ?: return null
        val ts = parts[5].toLongOrNull() ?: return null
        return MeshProbeResponse(parts[1], parts[2], parts[3], usedMs, ts)
    }
}

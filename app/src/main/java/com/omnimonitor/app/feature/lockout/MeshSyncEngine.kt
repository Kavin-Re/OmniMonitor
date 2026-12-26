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

    /**
     * Per-device G-Counter merge: element-wise max per senderId, summed for total cluster usage.
     */
    fun mergeGCounterMax(local: Map<String, Long>, remote: Map<String, Long>): Map<String, Long> {
        val merged = local.mapValues { it.value.coerceAtLeast(0L) }.toMutableMap()
        remote.forEach { (senderId, remoteVal) ->
            merged[senderId] = maxOf(merged[senderId] ?: 0L, remoteVal.coerceAtLeast(0L))
        }
        return merged
    }

    fun totalGCounterUsage(counter: Map<String, Long>): Long =
        counter.values.sumOf { it.coerceAtLeast(0L) }

    fun signProbe(secretBytes: ByteArray, payload: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secretBytes, "HmacSHA256"))
        val sig = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val hex = sig.joinToString("") { "%02x".format(it) }
        return "$payload|$hex"
    }

    fun verifyProbe(secretBytes: ByteArray, signedPayload: String): String? {
        val idx = signedPayload.lastIndexOf('|')
        if (idx <= 0 || idx >= signedPayload.length - 1) return null
        val payload = signedPayload.substring(0, idx)
        val providedHex = signedPayload.substring(idx + 1).lowercase()
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secretBytes, "HmacSHA256"))
        val expectedHex = mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return if (java.security.MessageDigest.isEqual(
                providedHex.toByteArray(Charsets.US_ASCII),
                expectedHex.toByteArray(Charsets.US_ASCII)
            )
        ) payload else null
    }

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

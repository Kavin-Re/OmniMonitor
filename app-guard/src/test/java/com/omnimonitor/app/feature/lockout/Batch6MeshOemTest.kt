package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.resilience.OemCompatibilityRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch6MeshOemTest {

    @Test
    fun meshSyncEngine_crdtMaxMerge_isCommutativeAssociativeIdempotent() {
        assertEquals(420_000L, MeshSyncEngine.mergePoolUsageMax(420_000L, 180_000L))
        assertEquals(420_000L, MeshSyncEngine.mergePoolUsageMax(180_000L, 420_000L))
        assertEquals(420_000L, MeshSyncEngine.mergePoolUsageMax(420_000L, 420_000L))
        assertEquals(0L, MeshSyncEngine.mergePoolUsageMax(-50L, -10L))
    }

    @Test
    fun meshSyncEngine_probeRoundTripAndInvalidRejection() {
        val reqPayload = MeshSyncEngine.buildProbeRequest("pair-1", "phone-a", 1_700_000_000L)
        val req = MeshSyncEngine.parseProbeRequest(reqPayload)
        assertNotNull(req)
        assertEquals("pair-1", req!!.pairId)
        assertEquals("phone-a", req.senderId)

        val respPayload = MeshSyncEngine.buildProbeResponse("pair-1", "phone-b", "2026-12-26", 900_000L, 1_700_000_010L)
        val resp = MeshSyncEngine.parseProbeResponse(respPayload)
        assertNotNull(resp)
        assertEquals("2026-12-26", resp!!.cycleKey)
        assertEquals(900_000L, resp.usedMs)

        assertNull(MeshSyncEngine.parseProbeRequest("INVALID|1|2|3"))
        assertNull(MeshSyncEngine.parseProbeResponse("OMNI_PROBE_RESP1|bad"))
    }

    @Test
    fun meshSyncEngine_hmacSignAndGCounterSumOfMax() {
        val secret = "mesh-shared-secret-key".toByteArray(Charsets.UTF_8)
        val payload = MeshSyncEngine.buildProbeResponse("pair-1", "phone-a", "2026-12-26", 600_000L, 1_700_000_020L)
        val signed = MeshSyncEngine.signProbe(secret, payload)
        assertEquals(payload, MeshSyncEngine.verifyProbe(secret, signed))
        assertNull(MeshSyncEngine.verifyProbe("wrong-secret".toByteArray(Charsets.UTF_8), signed))

        val merged = MeshSyncEngine.mergeGCounterMax(
            mapOf("phone-a" to 400_000L, "phone-b" to 200_000L),
            mapOf("phone-a" to 300_000L, "phone-b" to 500_000L, "phone-c" to 100_000L)
        )
        assertEquals(1_000_000L, MeshSyncEngine.totalGCounterUsage(merged))
    }

    @Test
    fun oemCompatibilityRegistry_recognizesMajorOemsAndApi33PlusRescue() {
        val xiaomi = OemCompatibilityRegistry.evaluate(manufacturer = "Xiaomi", apiLevel = 34)
        assertTrue(xiaomi.needsAutostartSetting)
        assertTrue(xiaomi.supportsRestrictedSettingsRescue)

        val samsung = OemCompatibilityRegistry.evaluate(manufacturer = "Samsung", apiLevel = 31)
        assertFalse(samsung.needsAutostartSetting)
        assertFalse(samsung.supportsRestrictedSettingsRescue)

        val moto = OemCompatibilityRegistry.evaluate(manufacturer = "motorola", apiLevel = 35)
        assertTrue(moto.supportsRestrictedSettingsRescue)
        assertTrue(moto.recommendedAction.contains("Unrestricted"))
    }
}

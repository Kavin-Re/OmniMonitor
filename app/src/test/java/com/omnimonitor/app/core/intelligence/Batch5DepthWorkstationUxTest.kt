package com.omnimonitor.app.core.intelligence

import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.resilience.EncryptedBackupEngine
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.battery.ChargePhase
import com.omnimonitor.app.telemetry.network.BurnRateConfidenceInterval
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.radio.LinkAndInterfaceSnapshot
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.storage.StorageSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class Batch5DepthWorkstationUxTest {

    @Test
    fun intelligenceEngine_evaluatesRules114Through132() {
        val state = OmniUiState(
            dataPlanSettings = DataPlanSettings(mobileQuotaMb = 1000L),
            network = NetworkSnapshot(mobileBytes24h = 600L * 1024L * 1024L),
            burnRateConfidence = BurnRateConfidenceInterval(
                avgMbPerDay = 250.0,
                minDaysRemaining = 1.0,
                medianDaysRemaining = 2.0,
                maxDaysRemaining = 3.0
            ),
            chargePhase = ChargePhase.THERMAL_THROTTLE,
            battery = BatterySnapshot(temperatureCelsius = 43.0f),
            wakeCoincidencesCount = 12,
            storage = StorageSnapshot(totalBytes = 100_000L, freeBytes = 5_000L),
            radio = RadioSnapshot(activeTransport = "Wi-Fi", wifiRssiDbm = -88),
            linkAndInterfaces = LinkAndInterfaceSnapshot(privateDnsServer = "Off")
        )
        val report = IntelligenceEngine.evaluate(state)
        val ids = report.insights.map { it.ruleId }.toSet()
        assertTrue("#115 should trigger", "#115" in ids)
        assertTrue("#116 should trigger", "#116" in ids)
        assertTrue("#118 should trigger", "#118" in ids)
        assertTrue("#119 should trigger", "#119" in ids)
        assertTrue("#123 should trigger", "#123" in ids)
        assertTrue("#124 should trigger", "#124" in ids)
    }

    @Test
    fun encryptedBackupEngineV2_roundTripAndStreamingVerify() {
        val fakeSqlite = ("SQLite format 3\u0000" + "payload-data-1234567890").toByteArray(Charsets.UTF_8)
        val pass = "strong-passphrase-99".toCharArray()
        val encrypted = EncryptedBackupEngine.encryptBytes(fakeSqlite, pass)
        assertEquals(2.toByte(), encrypted[4]) // OMBK\x02
        assertTrue(EncryptedBackupEngine.verifyChunked(ByteArrayInputStream(encrypted), pass))
        assertFalse(EncryptedBackupEngine.verifyChunked(ByteArrayInputStream(encrypted), "wrong-pass".toCharArray()))
        val decrypted = EncryptedBackupEngine.decryptBytes(encrypted, pass)
        assertArrayEquals(fakeSqlite, decrypted)
    }

    @Test
    fun webCompanionServer_hostAndOriginValidation() {
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", "http://127.0.0.1:8765", 8765))
        assertTrue(WebCompanionServer.isAllowedHostAndOrigin("localhost:8765", null, 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("evil.com:8765", null, 8765))
        assertFalse(WebCompanionServer.isAllowedHostAndOrigin("127.0.0.1:8765", "https://evil.com", 8765))
    }
}

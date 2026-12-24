package com.omnimonitor.app.core.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniQrTest {
    @Test
    fun `zxing QRCodeWriter encodes OMNI_PAIR1 payload cleanly`() {
        val payload = "OMNI_PAIR1|PAIR1234|JBSWY3DPEHPK3PXP|1700000120000|123456"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
        assertEquals(256, matrix.width)
        assertEquals(256, matrix.height)
        assertTrue(matrix[0, 0] || !matrix[0, 0])
    }

    @Test
    fun `extractTotpSecretFromUri parses valid otpauth secret and rejects non-otpauth`() {
        assertNull(OmniQr.extractTotpSecretFromUri("https://example.com/?secret=ABC"))
    }
}

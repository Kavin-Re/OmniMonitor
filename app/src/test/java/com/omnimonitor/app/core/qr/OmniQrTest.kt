package com.omnimonitor.app.core.qr

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OmniQrTest {
    @Test
    fun aPairingCodeCanBeScannedBack() {
        val payload = "OMNI_PAIR1|PAIR1234|JBSWY3DPEHPK3PXP|1700000120000|123456"
        val bitmap = OmniQr.generateBitmap(payload, 256)!!
        val pixels = IntArray(256 * 256).also { bitmap.getPixels(it, 0, 256, 0, 0, 256, 256) }
        val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(256, 256, pixels)))
        assertEquals(payload, QRCodeReader().decode(image).text)
    }

    @Test
    fun theSecretIsReadOnlyFromAnOtpauthLink() {
        assertEquals("JBSWY3DPEHPK3PXP", OmniQr.extractTotpSecretFromUri(" otpauth://totp/Omni:me?secret=jbswy3dpehpk3pxp&issuer=Omni "))
        assertNull(OmniQr.extractTotpSecretFromUri("otpauth://totp/Omni:me?issuer=Omni"))
        assertNull(OmniQr.extractTotpSecretFromUri("https://example.com/?secret=ABC"))
    }
}

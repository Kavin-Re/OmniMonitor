package com.omnimonitor.app.core.qr

import org.junit.Assert.assertEquals
import org.junit.Test

class ScannerCameraTest {
    @Test
    fun closing_unbindsOnce() {
        var unbinds = 0
        val camera = ScannerCamera()
        camera.open { { unbinds++ } }
        camera.close()
        camera.close()
        assertEquals(1, unbinds)
    }

    @Test
    fun cameraThatBecomesReadyAfterClosing_isNeverBound() {
        var binds = 0
        val camera = ScannerCamera()
        camera.close()
        camera.open { binds++; {} }
        assertEquals(0, binds)
    }
}

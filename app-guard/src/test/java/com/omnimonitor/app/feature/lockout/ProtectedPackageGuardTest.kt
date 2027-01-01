package com.omnimonitor.app.feature.lockout

import android.telephony.TelephonyManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectedPackageGuardTest {
    @Test
    fun criticalPackagesAreHardBlocked() {
        listOf(
            "com.omnimonitor.app",
            "com.android.systemui",
            "com.android.settings",
            "com.google.android.dialer",
            "com.android.emergency",
            "com.google.android.permissioncontroller",
            "com.google.android.webview",
            "moe.shizuku.privileged.api",
            "com.google.android.apps.authenticator2",
            "com.beemdevelopment.aegis"
        ).forEach { pkg ->
            assertTrue("Expected $pkg to be protected", ProtectedPackageGuard.isProtectedStatic(pkg).isProtected)
        }

        val dynamicSet = setOf("com.example.launcher", "com.example.ime", "com.example.vpn")
        assertTrue(ProtectedPackageGuard.isProtectedStatic("com.example.launcher", dynamicSet).isProtected)
        assertTrue(ProtectedPackageGuard.isProtectedStatic("com.example.ime", dynamicSet).isProtected)
        assertTrue(ProtectedPackageGuard.isProtectedStatic("com.example.vpn", dynamicSet).isProtected)

        assertFalse(ProtectedPackageGuard.isProtectedStatic("com.supercell.brawlstars", dynamicSet).isProtected)
    }

    @Test
    fun overlayYieldsWhileRinging_orWhenTheCallItselfIsInFront() {
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(TelephonyManager.CALL_STATE_RINGING, 0, "game"))
        assertTrue(ProtectedPackageGuard.shouldYieldForCall(TelephonyManager.CALL_STATE_OFFHOOK, 0, "com.google.android.dialer"))
        assertFalse(ProtectedPackageGuard.shouldYieldForCall(TelephonyManager.CALL_STATE_OFFHOOK, 0, "game"))
        assertFalse(ProtectedPackageGuard.shouldYieldForCall(TelephonyManager.CALL_STATE_IDLE, 0, "com.google.android.dialer"))
    }

    @Test
    fun essentialUtilitiesRemainUntouched() {
        assertTrue(ProtectedPackageGuard.isUntouchedEssential("com.google.android.deskclock"))
        assertTrue(ProtectedPackageGuard.isUntouchedEssential("com.google.android.apps.maps"))
        assertTrue(ProtectedPackageGuard.isUntouchedEssential("com.example.mybank"))
        assertFalse(ProtectedPackageGuard.isUntouchedEssential("com.activision.callofduty.shooter"))
        assertTrue(ProtectedPackageGuard.isUntouchedEssential("com.example.stupidracer"))
        assertFalse(ProtectedPackageGuard.isUntouchedEssential("com.example.stupidracer", isGame = true))
    }
}

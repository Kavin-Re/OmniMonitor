package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityBlockerTest {
    @Test
    fun shouldInterceptPackage_blocksLockedGamesInstantly_neverProtectedOrDrillMode() {
        val locked = setOf("com.game.locked", "com.android.settings")
        assertTrue(UrlBarGamingWatcher.shouldInterceptPackage("com.game.locked", locked, drillMode = false))
        assertFalse(UrlBarGamingWatcher.shouldInterceptPackage("com.game.locked", locked, drillMode = true))
        assertFalse(UrlBarGamingWatcher.shouldInterceptPackage("com.android.settings", locked, drillMode = false))
    }
}

package com.omniguard.app

import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootAndSharedPhoneTest {
    @After
    fun tearDown() {
        PrivilegedShellExecutor.testExecutor = null
    }

    @Test
    fun withoutRootOrShizuku_onlyTheOverlayModeIsOffered() {
        assertFalse(PrivilegedShellExecutor.isAvailable())
        assertEquals("T1 Overlay Mode", PrivilegedShellExecutor.modeLabel())
    }

    @Test
    fun commandsAndTheirExitCode_goThroughTheExecutorUnchanged() {
        val commands = mutableListOf<String>()
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { commands += it; 3 to "refused" }
        assertTrue(PrivilegedShellExecutor.isAvailable())
        assertEquals(3 to "refused", PrivilegedShellExecutor.run("cmd package list packages"))
        assertEquals(listOf("cmd package list packages"), commands)
    }
}

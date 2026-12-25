package com.omnimonitor.app.feature.lockout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LockoutEnforcerSecurityTest {
    @Test
    fun executeSuspendAndUnsuspend_rejectShellMetacharactersAndNegativeUser() {
        var executed = false
        val executor = ShellCommandExecutor {
            executed = true
            0 to "ok"
        }

        val badPkg = LockoutEnforcer.executeSuspendCommand("com.game; rm -rf /", 0, executor)
        assertEquals(-1, badPkg.first)
        assertFalse(executed)

        val badUser = LockoutEnforcer.executeUnsuspendCommand("com.game.app", -1, executor)
        assertEquals(-1, badUser.first)
        assertFalse(executed)
    }
}

package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.core.shizuku.ShizukuShellExecutor
import org.junit.Assert.assertEquals
import org.junit.Test

class LockoutEnforcerCmdTest {
    @Test
    fun usesCmdPackageSuspendFirst_andFallsBackToPmSuspend() {
        val cmds = mutableListOf<String>()
        val okExec = ShellCommandExecutor { cmd -> cmds += cmd; 0 to "ok" }
        val (exitOk, _) = LockoutEnforcer.executeSuspendCommand("com.game.a", 0, okExec)
        assertEquals(0, exitOk)
        assertEquals(listOf("cmd package suspend --user 0 com.game.a"), cmds)

        cmds.clear()
        val fallbackExec = ShellCommandExecutor { cmd ->
            cmds += cmd
            if (cmd.startsWith("cmd package")) 1 to "unsupported" else 0 to "ok"
        }
        val (exitFb, _) = LockoutEnforcer.executeUnsuspendCommand("com.game.a", 0, fallbackExec)
        assertEquals(0, exitFb)
        assertEquals(
            listOf(
                "cmd package unsuspend --user 0 com.game.a",
                "pm unsuspend --user 0 com.game.a"
            ),
            cmds
        )
    }
}

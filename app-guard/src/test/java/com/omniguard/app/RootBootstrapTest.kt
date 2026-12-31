package com.omniguard.app

import com.omnimonitor.app.core.shizuku.PrivilegedResult
import com.omnimonitor.app.core.shizuku.PrivilegedResult.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootBootstrapTest {
    private val commands = mutableListOf<String>()
    private val watcher = "guard/com.omnimonitor.app.feature.lockout.UrlBarGamingWatcherService"

    private fun bootstrap(services: PrivilegedResult, failing: String = "nothing"): String =
        RootShellExecutor.bootstrapSharedPhonePermissions("guard") { command ->
            commands += command
            when {
                failing in command -> PrivilegedResult(Status.FAILED, 1, stderr = "denied")
                "settings get" in command -> services
                else -> PrivilegedResult(Status.OK, 0)
            }
        }

    private fun wrote() = commands.any { "settings put" in it }

    @Test
    fun aFailedRead_neverWritesTheServiceList() {
        for (status in listOf(Status.FAILED, Status.TIMED_OUT, Status.DENIED)) {
            val message = bootstrap(PrivilegedResult(status, 1, stdout = "a.b/c.D", stderr = "error"))
            assertFalse(wrote())
            assertFalse(message.contains("enabled."))
        }
    }

    @Test
    fun aListThatCannotBeUnderstood_isLeftAlone() {
        bootstrap(PrivilegedResult(Status.OK, 0, stdout = "a.b/c.D:Failure calling service"))
        assertFalse(wrote())
    }

    @Test
    fun theFirstFailure_stopsTheRest() {
        assertFalse(bootstrap(PrivilegedResult(Status.OK, 0), failing = "GET_USAGE_STATS").contains("enabled."))
        assertEquals(1, commands.size)
        assertFalse(bootstrap(PrivilegedResult(Status.OK, 0), failing = "settings put").contains("enabled."))
    }

    @Test
    fun otherServices_areKept() {
        val message = bootstrap(PrivilegedResult(Status.OK, 0, stdout = "a.b/c.D\n", stderr = "WARNING: linker"))
        assertTrue(message.endsWith("enabled."))
        assertTrue("settings put secure enabled_accessibility_services 'a.b/c.D:$watcher'" in commands)
        commands.clear()
        bootstrap(PrivilegedResult(Status.OK, 0, stdout = "null\n"))
        assertTrue("settings put secure enabled_accessibility_services '$watcher'" in commands)
    }
}

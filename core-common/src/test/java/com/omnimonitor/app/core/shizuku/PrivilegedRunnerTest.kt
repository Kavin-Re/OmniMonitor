package com.omnimonitor.app.core.shizuku

import com.omnimonitor.app.core.shizuku.PrivilegedResult.Status
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PrivilegedRunnerTest {
    private fun sh(script: String, timeoutMs: Long = 5_000, maxChars: Int = 1_000) =
        PrivilegedRunner.run(timeoutMs, maxChars) { ProcessBuilder("sh", "-c", script).start() }

    @Test
    fun theResult_saysHowTheCommandEnded() {
        assertEquals(PrivilegedResult(Status.OK, 0, "a\n", ""), sh("echo a"))
        assertEquals(PrivilegedResult(Status.FAILED, 3, "", "b\n"), sh("echo b >&2; exit 3"))
        assertEquals(Status.TIMED_OUT, sh("exec sleep 60", timeoutMs = 300).status)
        assertEquals(Status.DENIED, PrivilegedRunner.run { throw IOException("no su") }.status)
    }

    @Test
    fun output_isCutAtTheCap_whileTheCommandStillFinishes() {
        val r = sh("head -c 500000 /dev/zero | tr '\\0' a; exit 4", maxChars = 1_000)
        assertEquals(1_000, r.stdout.length)
        assertEquals(4, r.exitCode)
    }

    @Test
    fun withoutShizuku_commandsAreDenied() {
        assertEquals(Status.DENIED, PrivilegedRunner.shizuku("id").status)
        assertNull(ShizukuBridge.runCommand(arrayOf("id")))
        val (code, message) = ShizukuShellExecutor.run("id")
        assertEquals(-1, code)
        assertTrue(message.contains("Shizuku not available"))
    }
}

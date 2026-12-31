package com.omnimonitor.app.core.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedProcessTest {
    private fun sh(script: String): Process = ProcessBuilder("sh", "-c", script).start()

    @Test
    fun largeOutput_onBothStreams_isReturnedWhole() {
        val r = BoundedProcess.await(sh("head -c 1000000 /dev/zero | tr '\\0' a; head -c 300000 /dev/zero | tr '\\0' b >&2; exit 3"))
        assertEquals(3, r.exitCode)
        assertEquals(1_000_000, r.stdout.length)
        assertEquals(300_000, r.stderr.length)
    }

    @Test
    fun commandThatNeverEnds_returnsAfterTheTimeout() {
        val start = System.nanoTime()
        val r = BoundedProcess.await(sh("echo started; exec sleep 60"), timeoutMs = 500)
        assertTrue(r.timedOut)
        assertEquals("started", r.stdout.trim())
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test
    fun backgroundChildHoldingThePipe_doesNotBlock() {
        val start = System.nanoTime()
        val r = BoundedProcess.await(sh("sleep 60 & echo done"), timeoutMs = 1_000)
        assertEquals("done", r.stdout.trim())
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }
}

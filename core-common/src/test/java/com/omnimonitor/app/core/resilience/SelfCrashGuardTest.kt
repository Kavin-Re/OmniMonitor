package com.omnimonitor.app.core.resilience

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelfCrashGuardTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val file get() = File(context.filesDir, "crash_guard.log")
    private val systemHandler = Thread.getDefaultUncaughtExceptionHandler()

    @Before
    fun setUp() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(systemHandler)
        SelfCrashGuard.clearCrashHistory(context)
    }

    private fun crashAt(seconds: Long, boot: Int = 7, message: String = "x") =
        SelfCrashGuard.record(file, boot, seconds * 1_000L, "main", IllegalStateException(message))

    private fun safeMode() = SelfCrashGuard.evaluateSafeMode(SelfCrashGuard.readCrashes(file), 7)

    @Test
    fun twoCrashesInTwoMinutesAreALoop() {
        crashAt(100)
        assertFalse(safeMode())
        crashAt(200)
        assertTrue(safeMode())
        crashAt(900)
        assertFalse("the app ran for a while in between", safeMode())
    }

    @Test
    fun crashesOfAnotherStartOfThePhoneDoNotCount() {
        crashAt(100, boot = 6)
        crashAt(110)
        assertFalse(safeMode())
    }

    @Test
    fun aMessageCannotAddCrashes_andOldFilesAreIgnored() {
        crashAt(100, message = "first\n7|100500|main|fake\n7|100600|main|fake")
        assertEquals(1, SelfCrashGuard.readCrashes(file).size)
        file.writeText("1799999999000|main|IllegalStateException: a\n1799999999500|main|IllegalStateException: b\n")
        assertFalse(safeMode())
    }

    @Test
    fun aHealthyRunClearsTheHistory() {
        crashAt(1)
        crashAt(2)
        SelfCrashGuard.install(context)
        assertTrue(SelfCrashGuard.safeModeActive)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SelfCrashGuard.HEALTHY_AFTER_MS))
        assertFalse(SelfCrashGuard.safeModeActive)
        assertTrue(SelfCrashGuard.readCrashes(file).isEmpty())
    }

    private class CrashedByAdbException : RuntimeException("shell-induced crash")

    @Test
    fun aCrashFromAComputerIsRecognised() {
        assertTrue(SelfCrashGuard.isShellInduced(CrashedByAdbException()))
        assertFalse(SelfCrashGuard.isShellInduced(IllegalStateException("shell-induced crash")))
    }
}

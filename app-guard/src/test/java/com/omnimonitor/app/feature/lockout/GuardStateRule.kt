package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.database.AppDatabase
import java.lang.reflect.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.rules.ExternalResource

/**
 * Robolectric keeps the app's singletons between test classes, while the files and system services behind them are
 * replaced. This starts and ends each test with fresh ones.
 *
 * Next to a Compose rule use `@get:Rule(order = 0)`, so that the screen is gone before its database is closed.
 */
class GuardStateRule : ExternalResource() {
    override fun before() = reset()

    override fun after() {
        waitForBackgroundWork()
        reset()
    }

    private fun reset() {
        ScreenWork.dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher()
        AppDatabase.replaceWhileClosed { }
        WallClock.source = System::currentTimeMillis
        PrivilegedShellExecutor.testExecutor = null
        OwnerSession.clear()
        OwnerWindow.close()
        AccessibilityKeeper.resetForTest()
        SelfProtection.resetForTest()
        AdvancedProtection.resetForTest()
        RelayLimits.resetForTest()
        UrlBarGamingWatcherService.readsAtOnce = true
        TamperTimeout.clear()
        ShortsBreak.clear()
        LockdownWatch.resetForTest()
        OmniDeviceAdminReceiver.lockPhone = UrlBarGamingWatcherService::lockAndCloseLater
        AppUpdateManager.setProgress(com.omnimonitor.app.core.update.ReleaseUpdater.Progress.IDLE)
        OwnerSetupSecrets.cancelTotpSetup()
        OwnerSetupSecrets.markRecoveryCodesSaved()
        SharedAppSessionManager.endAdultSession(null)
        ParentModeManager.forgetInMemoryForTest()
        SharedAppSessionManager.clearChildSession()
        GameLaunchPromptManager.resetForTest()
        IdlePauseDetector.reset()
        com.omniguard.app.GuardNotificationListenerService.incomingCalls.clear()
        DailyWrapUpNotifier.resetForTest()
        ProtectionHeartbeat.resetForTest()
        ChildStatusPublisher.resetForTest()
        ScheduleAndBurstEngine.clearBurstHistory()
        BlockerLauncher.onLockScreenVisible(true) // Drops a check that is still waiting.
        BlockerLauncher.onLockScreenVisible(false)
        resetCoordinator()
        setStatic(UrlBarGamingWatcher, "installedBrowsers", emptySet<String>())
        UrlBarGamingWatcher.interactiveWindowPackages = emptySet()
        UrlBarGamingWatcher.pictureInPicturePackages = emptySet()
        clearFlow(UrlBarGamingWatcher, "_lastMatch")
        setStatic(UrlBarGamingWatcher, "heldBack", null)
        setStatic(UrlBarGamingWatcher, "leavingUntilElapsedMs", 0L)
        setStatic(TrustedTimeClock, "appContext", null)
        clearFileProviderPaths()
        setStatic(TrustedTimeClock, "behindWallClock", false)
    }

    private fun resetCoordinator() {
        val coordinator = GameLockoutCoordinator
        coordinator.resetReconcilerForTest()
        // Written at once, so that a test can read the rows after each tick.
        UsageAccumulator.flushAfterMs = 0L
        kotlinx.coroutines.runBlocking { UsageAccumulator.clear() }
        coordinator.drillModeEnabled = false
        coordinator.currentlyLockedPackages = emptySet()
        setStatic(coordinator, "lockedRuleByPackage", emptyMap<String, String>())
        clearFlow(coordinator, "_liveBanner")
        // The settings of a new install: schedules off, no session running.
        coordinator.loadPersistedState(ApplicationProvider.getApplicationContext<Context>())
        // By kind, not by name: a counter or a cache added later is reset too.
        for (field in coordinator.javaClass.declaredFields.filter { Modifier.isStatic(it.modifiers) }) {
            field.isAccessible = true
            when (val value = field.get(null)) {
                is ForegroundEventCursor -> value.javaClass.declaredFields
                    .filter { it.type == Long::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers) }
                    .forEach { it.isAccessible = true; it.setLong(value, 0L) }
                is Long -> if (!Modifier.isFinal(field.modifiers)) field.set(null, 0L)
                is MutableMap<*, *> -> if (Modifier.isFinal(field.modifiers)) value.clear()
                // VISIBILITY_EVENTS and similar constants keep their content.
                is MutableSet<*> -> if (field.name == "sentWarnings") value.clear()
            }
        }
    }

    /** FileProvider remembers the folders of the first test, and every test has its own data folder. */
    private fun clearFileProviderPaths() {
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
        (cache as MutableMap<*, *>).clear()
    }

    private fun setStatic(owner: Any, name: String, value: Any?) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, value)

    @Suppress("UNCHECKED_CAST")
    private fun clearFlow(owner: Any, name: String) {
        val field = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        (field.get(null) as MutableStateFlow<Any?>).value = null
    }

    /** A coroutine that is still running could open the database again after it was closed and keep it for the next test. */
    private fun waitForBackgroundWork() {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (isBusy() && System.nanoTime() < deadline) Thread.sleep(5)
    }

    private fun isBusy(): Boolean = Thread.getAllStackTraces().any { (thread, stack) ->
        (thread.name.startsWith("DefaultDispatcher-worker") || thread.name.startsWith("arch_disk_io")) &&
            stack.any { it.className.startsWith("com.omni") || it.className.startsWith("androidx.room") }
    }
}

/**
 * For tests that hand window trees to the service. A match starts a tick on another thread, which reads the same trees,
 * and Robolectric's copy of AccessibilityNodeInfo fails at random when two threads use it.
 */
internal fun UrlBarGamingWatcherService.stopBackgroundTicksForTest() {
    val scope = UrlBarGamingWatcherService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.get(this)
    (scope as CoroutineScope).cancel()
}

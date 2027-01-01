package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omniguard.app.PrivilegedShellExecutor
import com.omnimonitor.app.core.PermissionChecker
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LockSelfTestResult(val message: String) {
    PASSED("The monitor is running and the lock screen opened."),
    PASSED_WITHOUT_SCREEN("The monitor is running and this phone can suspend locked apps directly."),
    PRACTICE_MODE("Practice mode is on, so apps are not really locked. Turn it off and test again."),
    NO_USAGE_ACCESS("OmniGuard cannot see which app is open. Allow Usage Access and test again."),
    NO_LOCK_PERMISSION("OmniGuard cannot show the lock screen. Allow Display over other apps or turn on the Accessibility service."),
    MONITOR_NOT_RUNNING("The monitor did not start. Check the battery settings for OmniGuard."),
    LOCK_SCREEN_BLOCKED("Android did not open the lock screen. Turn on the Accessibility service and test again.");

    val passed: Boolean get() = this == PASSED || this == PASSED_WITHOUT_SCREEN
}

/** Locks an app that does not exist, along the same path as a real lock. Takes at most 10 seconds. */
object LockSelfTest {
    private const val STEP_LIMIT_MS = 5_000L

    @Volatile
    private var shown: CompletableDeferred<Unit>? = null

    internal fun onLockScreenShown() {
        shown?.complete(Unit)
    }

    suspend fun run(context: Context, stepLimitMs: Long = STEP_LIMIT_MS): LockSelfTestResult =
        test(context, stepLimitMs).also { if (it.passed) SetupProgress.setProofDone(context) }

    private suspend fun test(context: Context, stepLimitMs: Long): LockSelfTestResult {
        if (GameLockoutCoordinator.drillModeEnabled) return LockSelfTestResult.PRACTICE_MODE
        if (!PermissionChecker.hasUsageStatsPermission(context)) return LockSelfTestResult.NO_USAGE_ACCESS
        val canShowScreen = Settings.canDrawOverlays(context) || UrlBarGamingWatcherService.instance != null
        val canSuspend = withContext(Dispatchers.IO) {
            DeviceOwnerEnforcer.isDeviceOwner(context) || PrivilegedShellExecutor.isAvailable()
        }
        if (!canShowScreen && !canSuspend) return LockSelfTestResult.NO_LOCK_PERMISSION

        val startedAt = SystemClock.uptimeMillis()
        GameLockoutCoordinator.startEnforcementService(context)
        val ticked = withTimeoutOrNull(stepLimitMs) {
            while (ProtectionHeartbeat.ageMs() > SystemClock.uptimeMillis() - startedAt) delay(100L)
        }
        if (ticked == null) return LockSelfTestResult.MONITOR_NOT_RUNNING
        if (!canShowScreen) return LockSelfTestResult.PASSED_WITHOUT_SCREEN

        val screen = CompletableDeferred<Unit>().also { shown = it }
        BlockerLauncher.launch(
            context,
            Intent(context, LockedAppActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(LockedAppActivity.EXTRA_SELF_TEST, true)
                putExtra(LockedAppActivity.EXTRA_REASON, "Testing the lock")
            }
        )
        val opened = withTimeoutOrNull(stepLimitMs) { screen.await() }
        shown = null
        return if (opened != null) LockSelfTestResult.PASSED else LockSelfTestResult.LOCK_SCREEN_BLOCKED
    }
}

@Composable
fun LockSelfTestCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var result by rememberSaveable { mutableStateOf<LockSelfTestResult?>(null) }
    GroupedSection(title = "Test the lock", modifier = modifier) {
        Text(
            "Opens the lock screen for a moment to check that locking works on this phone. Takes up to 10 seconds.",
            style = MaterialTheme.typography.bodyMedium
        )
        result?.let {
            StatusPill(text = if (it.passed) "Passed" else "Not working", tone = if (it.passed) StatusTone.GOOD else StatusTone.CRITICAL)
            Text(it.message, style = MaterialTheme.typography.bodySmall)
        }
        Button(
            enabled = !running,
            onClick = {
                running = true
                result = null
                scope.launch {
                    try {
                        result = LockSelfTest.run(context)
                    } finally {
                        running = false
                    }
                }
            }
        ) { Text(if (running) "Testing…" else "Run test") }
    }
}

package com.omniguard.app

import com.omnimonitor.app.feature.lockout.waitOnMain
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.shizuku.ShellCommandExecutor
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GuardStateRule
import com.omnimonitor.app.feature.lockout.LockedAppActivity
import com.omnimonitor.app.feature.lockout.OwnerSession
import com.omnimonitor.app.feature.lockout.ParentCommandEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class SharedPhoneScreensTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: () -> Boolean) = compose.waitOnMain(30_000) { what() }

    @Before
    fun setUp() {
        PrivilegedShellExecutor.testExecutor = ShellCommandExecutor { 0 to "" }
        ParentCommandEngine.setLocalParentPin(context, "4829")
        runBlocking { GameLockoutCoordinator.ensureDefaultGamesPool(context) }
    }

    @Test
    fun theApp_showsTheConsoleOnlyWhileAParentIsUnlocked() {
        if (!BuildConfig.SHARED_PHONE_ONLY) return
        ActivityScenario.launch(GuardMainActivity::class.java).use {
            waitFor { shows("Time Left Today") }
            for (tab in listOf("Overview", "Apps", "Rules", "Guard")) assertEquals(tab, false, shows(tab))
            OwnerSession.open()
            waitFor { shows("Overview") && shows("Guard") }
            OwnerSession.clear()
            waitFor { shows("Time Left Today") && !shows("Overview") }
        }
    }

    private fun cornerOfTheLockScreen(asks: Boolean): Double {
        val intent = Intent(context, LockedAppActivity::class.java)
            .putExtra(LockedAppActivity.EXTRA_PACKAGE_NAME, "com.example.racer")
            .putExtra(LockedAppActivity.EXTRA_RULE_ID, GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID)
            .putExtra(LockedAppActivity.EXTRA_LAUNCH_PROMPT, asks).putExtra(LockedAppActivity.EXTRA_REMAINING_MINUTES, 30)
        var light = 0.0
        ActivityScenario.launch<LockedAppActivity>(intent).use { scenario ->
            waitFor { shows(if (asks) "Not Now" else "Go Home") }
            // The saved theme arrives a moment after the first frame.
            repeat(10) { compose.mainClock.advanceTimeBy(100); compose.waitForIdle(); Thread.sleep(20) }
            scenario.onActivity {
                val view = it.window.decorView
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                light = ColorUtils.calculateLuminance(bitmap.getPixel(4, view.height / 2))
            }
        }
        return light
    }

    @Test
    fun atNight_evenTheLightThemeOpensDark() {
        runBlocking { DataPlanPreferences(context).setThemeMode(OmniThemeMode.LIGHT) }
        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", false)
        assertTrue("bright by day", cornerOfTheLockScreen(asks = false) > 0.8)
        GameLockoutCoordinator.setSleepWindow(context, 0, 23 * 60 + 59)
        GameLockoutCoordinator.setScheduleEnabled(context, "sleep", true)
        for (asks in listOf(false, true)) assertTrue("dark at night", cornerOfTheLockScreen(asks) < 0.05)
    }

    @Test
    fun beforeTheFirstFrame_theWindowIsDark() {
        for (night in listOf("night", "notnight")) {
            org.robolectric.RuntimeEnvironment.setQualifiers("+$night")
            val theme = context.resources.newTheme().apply { applyStyle(R.style.GuardTheme, true) }
            val color = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground)).let { it.getColor(0, -1).also { _ -> it.recycle() } }
            assertTrue(night, ColorUtils.calculateLuminance(color) < 0.05)
        }
    }
}

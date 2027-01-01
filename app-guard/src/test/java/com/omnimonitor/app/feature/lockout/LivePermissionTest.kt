package com.omnimonitor.app.feature.lockout

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/** Permissions change in split screen, without this screen being resumed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = android.app.Application::class)
class LivePermissionTest {
    @get:Rule(order = 0)
    val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theSetupCardFollowsAPermissionThatChangesWhileTheScreenStaysOpen() {
        ShadowSettings.setCanDrawOverlays(false)
        compose.setContent { LockoutRoute(usageAccessGranted = false) }
        compose.waitForIdle()
        fun ready() = (1..11).single { compose.onAllNodesWithText("Setup • $it of ", substring = true).fetchSemanticsNodes().isNotEmpty() }
        val before = ready()
        ShadowSettings.setCanDrawOverlays(true)
        compose.mainClock.advanceTimeBy(LiveAccess.RECHECK_MS + 500)
        compose.waitOnMain(5_000) { ready() == before + 1 }
        ShadowSettings.setCanDrawOverlays(false)
        compose.mainClock.advanceTimeBy(LiveAccess.RECHECK_MS + 500)
        compose.waitOnMain(5_000) { ready() == before }
    }
}

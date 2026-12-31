package com.omnimonitor.app.feature.lockout

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.omniguard.app.BuildConfig
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs in both flavors: pairing with another phone exists only in the family app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FlavorTabsTest {
    @get:Rule(order = 0)
    val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onlyTheFamilyApp_hasAFamilyTab() {
        compose.setContent { LockoutRoute(usageAccessGranted = true) }
        compose.waitForIdle()
        val sharedOnly = BuildConfig.SHARED_PHONE_ONLY
        compose.onAllNodesWithText("Family").assertCountEquals(if (sharedOnly) 0 else 1)
        compose.onAllNodesWithText("Apps").assertCountEquals(if (sharedOnly) 1 else 0)
        compose.onAllNodesWithText("Rules").assertCountEquals(1)
    }
}

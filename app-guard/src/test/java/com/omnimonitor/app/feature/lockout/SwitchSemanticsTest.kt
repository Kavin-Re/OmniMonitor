package com.omnimonitor.app.feature.lockout

import com.omnimonitor.app.ui.components.SwitchRow
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SwitchSemanticsTest {
    @get:Rule(order = 0) val state = GuardStateRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val isSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @After
    fun tearDown() {
        // Not closed: the screen under test is still collecting from it.
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    @Test
    fun labelAndSwitch_areOneControl() {
        var on by mutableStateOf(false)
        compose.setContent { SwitchRow(checked = on, onCheckedChange = { on = it }) { Text("Night Quiet") } }
        compose.onNode(isSwitch and hasText("Night Quiet")).assertIsOff().performClick()
        compose.onNode(isSwitch and hasText("Night Quiet")).assertIsOn()
    }

    @Test
    fun consoleSwitches_carryTheirLabel() {
        compose.setContent { LockoutRoute(usageAccessGranted = true, initialTabIndex = 2) }
        val label = hasText("10-second pause before a game")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(label)
        compose.onNode(isSwitch and label).assertIsOff()
    }

    @Test
    fun parentDoor_saysWhatTheLongPressDoes() {
        compose.setContent { ChildMySpaceScreen(DataPlanSettings(), {}, {}, {}) }
        val node = compose.onNodeWithText("My Space").fetchSemanticsNode()
        assertEquals("Open the parent console", node.config[SemanticsActions.OnLongClick].label)
    }
}

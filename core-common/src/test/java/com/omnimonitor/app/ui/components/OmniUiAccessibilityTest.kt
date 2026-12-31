package com.omnimonitor.app.ui.components

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // The other mode gives every letter a width of one pixel.
class OmniUiAccessibilityTest {
    private val compose = createComposeRule()

    /** The rule starts a plain activity, which a library manifest does not have. */
    private val activity = object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(activity).around(compose)

    private val names = listOf("Overview", "Restrictions", "Family phones", "Protection", "History")

    @Composable
    private fun NarrowPhone(fontScale: Float, content: @Composable () -> Unit) {
        val density = LocalDensity.current.density
        CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
            Box(Modifier.requiredWidth(360.dp)) { content() }
        }
    }

    private fun assertNotCut(name: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(name).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        val layout = layouts.single()
        val cut = layout.isLineEllipsized(0) || layout.size.width < floor(layout.multiParagraph.maxIntrinsicWidth)
        assertFalse("$name is cut off", cut)
    }

    @Test
    fun fiveTabsWithLargeText_areScrolledInsteadOfCut() {
        var picked = 0
        compose.setContent { NarrowPhone(1.3f) { SegmentedPillTabs(names, 4, { picked = it }) } }
        names.forEach(::assertNotCut)
        compose.onNodeWithText("History").assertIsDisplayed()
        compose.onNodeWithText("Restrictions").performScrollTo().performClick()
        assertEquals(1, picked)
    }

    @Test
    fun fiveTabsWithNormalText_areNotCut() {
        compose.setContent { NarrowPhone(1f) { SegmentedPillTabs(names, 0, {}) } }
        names.forEach(::assertNotCut)
    }

    @Test
    fun threeTabsWithLargeText_areNotCutEither() {
        val long = listOf("Restrictions", "Family phones", "Protection log")
        compose.setContent { NarrowPhone(1.3f) { SegmentedPillTabs(long, 0, {}) } }
        long.forEach(::assertNotCut)
    }

    @Test
    fun tabs_sayThatTheyAreTabsAndWhichIsSelected() {
        compose.setContent { SegmentedPillTabs(listOf("Day", "Week"), 1, {}) }
        val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNodeWithText("Day").assert(isTab).assertIsNotSelected()
        compose.onNodeWithText("Week").assert(isTab).assertIsSelected()
    }

    @Test
    fun charts_haveASentenceWithLowestHighestAndLatest() {
        compose.setContent {
            Column {
                MetricLineChart("CPU", listOf(10f, 90f, 40f))
                ScrubbableLineChart("Battery", listOf(ChartPoint("a", 80f), ChartPoint("b", 20f)), "%")
                ProLineChart(listOf(ProChartPoint(5f, "a"), ProChartPoint(7f, "b")), "MB")
            }
        }
        compose.onNodeWithContentDescription("CPU: minimum 10.0, maximum 90.0, latest 40.0.").assertExists()
        compose.onNodeWithContentDescription("Battery: minimum 20.0 %, maximum 80.0 %, latest 20.0 %.").assertExists()
        compose.onNodeWithContentDescription("Line chart: minimum 5.0 MB, maximum 7.0 MB, latest 7.0 MB.").assertExists()
        assertEquals("CPU: no samples yet.", chartSummary("CPU", listOf(Float.NaN)))
    }

    @Test
    fun aScreenReaderCanStepThroughTheChartPoints() {
        val points = listOf(ChartPoint("Mon", 10f), ChartPoint("Tue", 20f), ChartPoint("Wed", 30f))
        compose.setContent {
            Column {
                ScrubbableLineChart("Battery", points, "%")
                ProLineChart(points.map { ProChartPoint(it.value, it.label) }, "MB")
            }
        }
        for ((name, unit) in listOf("Battery" to "%", "Line chart" to " MB")) {
            val chart = compose.onNodeWithContentDescription("$name: minimum", substring = true)
            fun state(value: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)
            chart.assert(state("Wed: 30.0$unit"))
            chart.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
            chart.assert(state("Tue: 20.0$unit"))
        }
    }

    @Test
    fun smallTreemapTiles_haveANameAndASize() {
        val items = listOf(TreemapInput("1", "Videos", 1024L * 1024 * 1000), TreemapInput("2", "Notes", 1024))
        compose.setContent { SquarifiedTreemap(items, {}) }
        compose.onNodeWithContentDescription("Notes, 1.0 KB").assertHasClickAction()
        compose.onAllNodesWithContentDescription("Videos, 1000.0 MB").assertCountEquals(1)
    }
}

package com.omniguard.app

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.runtime.State
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockPoolUsageEntity
import com.omnimonitor.app.feature.lockout.GameLockoutCoordinator
import com.omnimonitor.app.feature.lockout.GrantsLedger
import com.omnimonitor.app.feature.lockout.GuardStateRule
import com.omnimonitor.app.feature.lockout.TrustedTimeClock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class GuardWidgetTest {
    @get:Rule val state = GuardStateRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val manager = AppWidgetManager.getInstance(context)
    private val content = WidgetContent("45m left", "15m of 1h used", "Racer 15m", 25)

    private fun draw(size: GuardWidgetProvider.Size): View =
        GuardWidgetProvider.render(context, content, size).apply(context, FrameLayout(context))

    private fun View.shown(id: Int) = findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun eachSizeShowsOnlyWhatFits() {
        val small = draw(GuardWidgetProvider.Size.SMALL)
        assertEquals("45m left", small.findViewById<TextView>(R.id.widget_status).text.toString())
        assertTrue(small.shown(R.id.widget_refresh))
        assertFalse(small.shown(R.id.widget_progress) || small.shown(R.id.widget_used) || small.shown(R.id.widget_apps))
        val medium = draw(GuardWidgetProvider.Size.MEDIUM)
        assertEquals(25, medium.findViewById<ProgressBar>(R.id.widget_progress).progress)
        assertTrue(medium.shown(R.id.widget_progress) && !medium.shown(R.id.widget_apps))
        val large = draw(GuardWidgetProvider.Size.LARGE)
        assertTrue(large.shown(R.id.widget_used) && large.shown(R.id.widget_apps))
        assertEquals(
            listOf("SMALL", "SMALL", "MEDIUM", "LARGE"),
            listOf(0, 56, 100, 180).map { GuardWidgetProvider.sizeFor(it).name }
        )
    }

    /** WCAG asks for 4.5 to 1 for text of this size. */
    @Test
    fun textIsReadableInLightAndDark() {
        val backgrounds = listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES).map { night ->
            val config = Configuration(context.resources.configuration).apply { uiMode = night }
            val themed: Context = context.createConfigurationContext(config)
            val back = themed.getColor(R.color.widget_background)
            for (text in listOf(R.color.widget_text, R.color.widget_text_secondary)) {
                assertTrue(ColorUtils.calculateContrast(themed.getColor(text), back) >= 4.5)
            }
            back
        }
        assertNotEquals(backgrounds[0], backgrounds[1])
    }

    @Test
    fun theWidgetSaysWhatIsTrue() = runBlocking {
        val dao = AppDatabase.getInstance(context).lockDao()
        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
        dao.upsertRule(rule.copy(enabled = false))
        assertEquals("Limit is paused", GuardWidgetProvider.load(context).status)
        dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 90 * 60_000L))
        assertEquals("1h 30m left", GuardWidgetProvider.load(context).status)
        val key = GrantsLedger.allowance(context, rule, TrustedTimeClock.now(context = context).trustedUtcMs).cycleKey
        dao.upsertPoolUsage(LockPoolUsageEntity(rule.ruleId, key, "*", -1, 45 * 60_000L, false, 1L))
        val half = GuardWidgetProvider.load(context)
        assertEquals("45m left" to 50, half.status to half.percent)
        assertEquals("45m of 1h 30m used", half.used)
        dao.upsertRule(rule.copy(enabled = true, dailyBudgetMs = 0L))
        val none = GuardWidgetProvider.load(context)
        assertEquals("No play time is planned" to 100, none.status to none.percent)
    }

    @Test
    fun aTapOnRefreshDrawsTheWidgetAgain_andTheSpinnerGoes() {
        runBlocking {
            val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
            AppDatabase.getInstance(context).lockDao().upsertRule(rule.copy(enabled = false))
        }
        val id = shadowOf(manager).createWidget(GuardWidgetProvider::class.java, R.layout.guard_widget)
        GuardWidgetProvider().onReceive(
            context, Intent(context, GuardWidgetProvider::class.java).setAction(GuardWidgetProvider.ACTION_REFRESH_WIDGET)
        )
        fun view() = shadowOf(manager).getViewFor(id)
        fun status() = view().findViewById<TextView>(R.id.widget_status).text.toString()
        val end = System.nanoTime() + 20_000_000_000L
        while ((status() != "Limit is paused" || view().shown(R.id.widget_refreshing)) && System.nanoTime() < end) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertEquals("Limit is paused", status())
        assertTrue(view().shown(R.id.widget_refresh))
        assertFalse(view().shown(R.id.widget_refreshing))
    }

    @Test
    fun theWidgetOpensUsage_andTheIconOnlyRefreshes() {
        val view = draw(GuardWidgetProvider.Size.LARGE)
        view.findViewById<View>(R.id.widget_root).performClick()
        val opened = shadowOf(context).nextStartedActivity
        assertEquals(ComponentName(context, GuardMainActivity::class.java), opened.component)
        assertEquals(GuardMainActivity.ROUTE_USAGE, opened.getStringExtra(GuardMainActivity.EXTRA_NAVIGATE_TO))
        view.findViewById<View>(R.id.widget_refresh).performClick()
        assertEquals(GuardWidgetProvider.ACTION_REFRESH_WIDGET, shadowOf(context).broadcastIntents.last().action)
        assertEquals(null, shadowOf(context).nextStartedActivity)
    }

    @Test
    fun pinningDependsOnTheHomeScreen() {
        shadowOf(manager).setRequestPinAppWidgetSupported(false)
        assertFalse(GuardWidgetProvider.requestPin(context))
        shadowOf(manager).setRequestPinAppWidgetSupported(true)
        assertTrue(GuardWidgetProvider.requestPin(context))
    }

    @Test
    @Config(sdk = [34])
    fun aRepeatedUsageLinkIsANewRequest() {
        val usage = GuardMainActivity.usageIntent(context)
        ActivityScenario.launch<GuardMainActivity>(usage).use { scenario ->
            fun read(activity: GuardMainActivity, name: String): Any? =
                (GuardMainActivity::class.java.getDeclaredField("${name}State\$delegate").apply { isAccessible = true }
                    .get(activity) as State<*>).value
            scenario.onActivity {
                assertEquals(true, read(it, "openUsage"))
                val first = read(it, "navigationRequest") as Int
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, usage)
                assertEquals(first + 1, read(it, "navigationRequest"))
            }
        }
    }
}

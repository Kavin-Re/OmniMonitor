package com.omnimonitor.app.core

import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import com.omnimonitor.app.core.rules.AutomationRulesEngine
import com.omnimonitor.app.feature.search.CommandPaletteSearch
import com.omnimonitor.app.feature.search.PaletteActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionEngineTest {
    @Test
    fun `intelligence engine maps every rule #101-#113 to non-empty next best action`() {
        for (i in 101..113) {
            val nba = IntelligenceEngine.actionFor("#$i")
            assertTrue(nba.label.isNotBlank())
            assertTrue(nba.route.isNotBlank())
            assertTrue(nba.soWhat.isNotBlank())
        }
    }

    @Test
    fun `command palette matches action verbs and installed apps`() {
        val markResults = CommandPaletteSearch.search("mark", emptyList())
        assertTrue(markResults.any { it.actionType == PaletteActionType.MARK_MOMENT })

        val probeResults = CommandPaletteSearch.search("probe", emptyList())
        assertTrue(probeResults.any { it.actionType == PaletteActionType.RUN_HEALTH_PROBE })

        val appResults = CommandPaletteSearch.search(
            "chrom",
            emptyList(),
            listOf("Chrome" to "com.android.chrome")
        )
        val chrome = appResults.firstOrNull { it.actionType == PaletteActionType.OPEN_DOSSIER }
        assertEquals("com.android.chrome", chrome?.actionArg)
    }

    @Test
    fun `notification router enforces anti-fatigue cooldowns and 5 built-in recipes exist`() {
        assertEquals(5, AutomationRulesEngine.builtInRecipes.size)
        assertTrue(OmniNotificationRouter.shouldNotify("test_key_1", 60_000L, nowMs = 1_000_000L))
        assertFalse(OmniNotificationRouter.shouldNotify("test_key_1", 60_000L, nowMs = 1_030_000L))
        assertTrue(OmniNotificationRouter.shouldNotify("test_key_1", 60_000L, nowMs = 1_061_000L))
    }
}

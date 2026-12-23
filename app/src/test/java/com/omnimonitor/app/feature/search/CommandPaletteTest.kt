package com.omnimonitor.app.feature.search

import com.omnimonitor.app.core.timeline.TimelineEvent
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandPaletteTest {
    @Test
    fun search_matchesModulesAndTimelineEvents() {
        val events = listOf(
            TimelineEvent(1L, 1000L, 100L, "b1", "HOTSPOT", "WifiManager", 0.9f, "Hotspot turned ON")
        )
        val modResults = CommandPaletteSearch.search("battery", events)
        assertTrue(modResults.any { it.targetRoute == "battery" })

        val evResults = CommandPaletteSearch.search("Hotspot turned ON", events)
        assertTrue(evResults.any { it.id == "ev_1" })
    }
}

package com.omnimonitor.app.core.rules

import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.export.SafeReportExporter
import com.omnimonitor.app.core.timeline.TimelineComparisonEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SprintB2Test {
    @Test
    fun rulesEngine_respectsHysteresisCooldownAndKillSwitch() {
        AutomationRulesEngine.globalKillSwitch = false
        val rule = AlertRule("temp", "BatteryTemp", triggerAbove = 42.0, clearBelow = 38.0, cooldownMs = 60_000L)
        val r1 = AutomationRulesEngine.evaluate(rule, 43.0, RuleEvalState(), nowUtcMs = 100_000L)
        assertTrue(r1.fired)
        assertTrue(r1.nextState.active)

        // Still above clearBelow (38.0): stays active, does not re-fire
        val r2 = AutomationRulesEngine.evaluate(rule, 39.5, r1.nextState, nowUtcMs = 110_000L)
        assertFalse(r2.fired)
        assertTrue(r2.nextState.active)

        // Drops below clearBelow: clears hysteresis
        val r3 = AutomationRulesEngine.evaluate(rule, 37.5, r2.nextState, nowUtcMs = 120_000L)
        assertFalse(r3.fired)
        assertFalse(r3.nextState.active)

        // Re-triggers within cooldownMs: blocked by cooldown
        val r4 = AutomationRulesEngine.evaluate(rule, 44.0, r3.nextState, nowUtcMs = 130_000L)
        assertFalse(r4.fired)
        assertEquals("COOLDOWN_ACTIVE", r4.reason)

        // Kill switch disables evaluation
        AutomationRulesEngine.globalKillSwitch = true
        val r5 = AutomationRulesEngine.evaluate(rule, 50.0, RuleEvalState(), nowUtcMs = 200_000L)
        assertFalse(r5.fired)
        AutomationRulesEngine.globalKillSwitch = false
    }

    @Test
    fun compareWindowsAndAskTimeline_workAccurately() {
        val eA = listOf(DeviceEventEntity(1, 1000L, 10L, "b", null, null, "NOTIF_POSTED", "notif", "k1", 1f, "Msg", null))
        val eB = listOf(
            DeviceEventEntity(2, 2000L, 20L, "b", null, null, "HOTSPOT_ON", "hotspot", "k2", 1f, "Tether started", null),
            DeviceEventEntity(3, 3000L, 30L, "b", null, null, "NOTIF_POSTED", "notif", "k3", 1f, "Msg2", null)
        )
        val cmp = TimelineComparisonEngine.compare("Yesterday", eA, "Today", eB)
        assertEquals(1, cmp.deltaEvents)
        assertTrue(TimelineComparisonEngine.askTimeline("when did hotspot turn on?", eB).contains("1 hotspot"))
    }

    @Test
    fun safeReportExporter_escapesXssAndCsvFormulaInjection() {
        val e = DeviceEventEntity(1, 1000L, 10L, "b", null, null, "NOTE", "user", "k", 1f, "=SUM(1,2)<script>alert(1)</script>", null)
        val html = SafeReportExporter.exportSafeHtml("Report", listOf(e))
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("&lt;script&gt;"))

        val csv = SafeReportExporter.exportSafeCsv(listOf(e))
        assertTrue(csv.contains("\"'=SUM(1,2)<script>alert(1)</script>\""))
    }
}

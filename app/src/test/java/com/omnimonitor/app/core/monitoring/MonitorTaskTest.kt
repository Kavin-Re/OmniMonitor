package com.omnimonitor.app.core.monitoring

import org.junit.Assert.assertEquals
import org.junit.Test

class MonitorTaskTest {
    @Test
    fun monitorTasks_haveUniqueIds() {
        val ids = MonitorTask.entries.map { it.id }.toSet()
        assertEquals(MonitorTask.entries.size, ids.size)
    }

    @Test
    fun failureCodes_coverAllNineDetectors() {
        assertEquals(9, FailureCode.entries.size)
    }
}

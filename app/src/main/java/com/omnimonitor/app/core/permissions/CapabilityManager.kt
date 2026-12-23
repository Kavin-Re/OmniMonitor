package com.omnimonitor.app.core.permissions

import android.content.Context
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.CapabilitySnapshotEntity
import com.omnimonitor.app.core.diagnostics.ApiCapabilityChecker
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.timeline.TimeUtils

class CapabilityManager(
    private val context: Context,
    private val db: AppDatabase
) {
    private var lastStates: Map<String, String> = emptyMap()

    suspend fun evaluateAndRecordTransitions(): List<ApiDiagnosticItem> {
        val items = ApiCapabilityChecker.runDiagnostics(context)
        val now = TimeUtils.nowUtcMs()
        val dao = db.sprint0Dao()

        items.forEach { item ->
            val stateName = item.state.name
            if (lastStates[item.name] != stateName) {
                dao.insertCapabilitySnapshot(
                    CapabilitySnapshotEntity(
                        timestampUtc = now,
                        capabilityName = item.name,
                        state = stateName,
                        detail = item.detail
                    )
                )
            }
        }
        lastStates = items.associate { it.name to it.state.name }
        return items
    }
}

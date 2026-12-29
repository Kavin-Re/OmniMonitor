package com.omnimonitor.app.core.permissions

import android.content.Context
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.timeline.TimeUtils

fun interface CapabilitySnapshotStore {
    suspend fun record(timestampUtc: Long, capabilityName: String, state: String, detail: String)
}

class CapabilityManager(
    private val context: Context,
    private val diagnosticsProvider: (Context) -> List<ApiDiagnosticItem> = { emptyList() },
    private val snapshotStore: CapabilitySnapshotStore? = null
) {
    private var lastStates: Map<String, String> = emptyMap()

    suspend fun evaluateAndRecordTransitions(): List<ApiDiagnosticItem> {
        val items = diagnosticsProvider(context)
        val now = TimeUtils.nowUtcMs()

        items.forEach { item ->
            val stateName = item.state.name
            if (lastStates[item.name] != stateName) {
                snapshotStore?.record(
                    timestampUtc = now,
                    capabilityName = item.name,
                    state = stateName,
                    detail = item.detail
                )
            }
        }
        lastStates = items.associate { it.name to it.state.name }
        return items
    }
}

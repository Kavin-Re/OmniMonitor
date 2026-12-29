package com.omnimonitor.app.core.diagnostics

enum class CapabilityState {
    AVAILABLE,
    NEEDS_ACCESS,
    RESTRICTED,
    UNAVAILABLE
}

data class ApiDiagnosticItem(
    val name: String,
    val category: String,
    val state: CapabilityState,
    val detail: String
)

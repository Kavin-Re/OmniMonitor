package com.omnimonitor.app.feature.lockout

import androidx.compose.runtime.Composable
import com.omniguard.app.AppUpdateWorker
import com.omnimonitor.app.ui.components.ReleaseUpdateCard

/** Updates of OmniGuard. Every control asks for the owner first. */
@Composable
fun AppUpdateCard(gate: OwnerGateState, refreshKey: Any?, onMessage: (String) -> Unit) = ReleaseUpdateCard(
    updater = AppUpdateManager,
    schedule = AppUpdateWorker,
    onMessage = onMessage,
    refreshKey = refreshKey,
    // On a child's phone the settings page would be closed again at once.
    beforePermissionPage = { OwnerWindow.open(endsOnLeave = true) },
    ask = { label, action -> gate.require(label, action = action) }
)

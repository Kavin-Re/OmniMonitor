package com.omnimonitor.app.ui.components

import android.Manifest
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.notifications.NotificationAccess
import com.omnimonitor.app.core.notifications.NotificationTier
import com.omnimonitor.app.core.notifications.OmniNotificationRouter

/** Whether warnings can be seen, and how to ask for it. */
@Stable
class AlertsAccess internal constructor(isOn: Boolean) {
    var isOn by mutableStateOf(isOn)
        internal set
    internal var ask: () -> Unit = {}
    internal var fix: () -> Unit = {}

    /** Call when the user turns on something that warns. Android shows its question only while that is allowed. */
    fun askIfNeeded() = ask()
}

@Composable
fun rememberAlertsAccess(): AlertsAccess {
    val context = LocalContext.current
    fun canShow() = OmniNotificationRouter.canShow(context, NotificationTier.P2_HEADS_UP)
    val access = remember { AlertsAccess(canShow()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access.isOn = canShow() }
    // The settings page gives no result.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access.isOn = canShow() }
    access.ask = {
        if (NotificationAccess.canAsk(context as? Activity)) {
            NotificationAccess.markAsked(context)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    access.fix = {
        if (NotificationAccess.canAsk(context as? Activity)) access.ask()
        else runCatching { context.startActivity(NotificationAccess.settingsIntent(context)) }
    }
    return access
}

/** Says that warnings are hidden, wherever something is set up that should warn. */
@Composable
fun AlertsOffNotice(access: AlertsAccess) {
    if (access.isOn) return
    Text(
        "Alerts are off. Android hides every warning of this app until you allow notifications.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
    OutlinedButton(onClick = access.fix) { Text("Allow Notifications") }
}

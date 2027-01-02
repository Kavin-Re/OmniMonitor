package com.omnimonitor.app.feature.lockout

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val OWNER_PAGE_INPUT_TAG = "owner_page_input"

/**
 * Stands in front of a system page that could weaken the guard. A right code opens that page for a short time and
 * grants no app time. There is no fingerprint button, because everybody who uses a shared phone may have enrolled one.
 */
@Composable
fun OwnerPageScreen(surface: GuardSurface, onAllowed: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var code by remember(surface) { mutableStateOf("") }
    var error by remember(surface) { mutableStateOf<String?>(null) }
    var checking by remember(surface) { mutableStateOf(false) }
    var doorOpen by remember(surface) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }
    fun submit() {
        if (checking) return
        checking = true
        scope.launch {
            val outcome = withContext(ScreenWork.dispatcher) { allowPage(context, surface, code) }
            checking = false
            if (outcome.authorized) {
                onAllowed()
            } else {
                code = ""
                error = outcome.message
            }
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            StatusPill(text = "Protected page", tone = StatusTone.INFO)
            Text(
                "This page is for a parent",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Text(
                surface.explanation,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!doorOpen) {
                Button(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
                ParentLink({ doorOpen = true })
                return@Column
            }
            OwnerCodeField(code, { code = it }, OWNER_PAGE_INPUT_TAG, onDone = ::submit)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onLeave, modifier = Modifier.weight(1f)) { Text("Go Home") }
                Button(
                    enabled = code.isNotBlank() && !checking,
                    onClick = ::submit,
                    modifier = Modifier.weight(1f)
                ) { Text(if (surface == GuardSurface.LOCKDOWN) "Continue" else "Open Page") }
            }
            Text(
                if (surface == GuardSurface.LOCKDOWN) "The next page turns on one setting of OmniGuard. After that, Settings opens as usual."
                else if (surface == GuardSurface.SETTINGS_PIN) "With the PIN it opens until you leave Settings, for 10 minutes at most."
                else if (surface == GuardSurface.PARENT_PAGE) "With the PIN it opens for 2 minutes. If it is gone, open it again. No app time is given."
                else if (surface == GuardSurface.TIME_OUT) "The PIN ends the break at once. Otherwise it ends by itself."
                else "With the PIN it opens for 2 minutes, or until you leave it. No app time is given.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

private suspend fun allowPage(context: android.content.Context, surface: GuardSurface, code: String): TotpChallengeOutcome {
    val dao = AppDatabase.getInstance(context).lockDao()
    val outcome = TotpVerificationService.verifyWithPinOrTotp(
        context, dao, code, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime(),
        action = "Protected settings opened"
    )
    if (outcome.authorized) {
        OwnerWindow.open(endsOnLeave = true)
        OwnerAuth.recordEvent(dao, "OWNER_PAGE_OPENED", surface.name)
    }
    return outcome
}

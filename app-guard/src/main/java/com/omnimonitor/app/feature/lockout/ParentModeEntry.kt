package com.omnimonitor.app.feature.lockout

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val PARENT_MODE_INPUT_TAG = "parent_mode_input"
internal const val PARENT_MODE_OPEN_LABEL = "Parent? Pause Limits"
internal const val PARENT_MODE_START_LABEL = "Start Parent Mode"

/** The code field and the button that start Parent Mode. Closed at first, so a child sees one quiet line. */
@Composable
internal fun ParentModeEntry(onStarted: () -> Unit, modifier: Modifier = Modifier, startOpen: Boolean = false) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(startOpen) }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    // A code that was typed and left behind must not wait here for the next person.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { code = "" }

    if (!open) {
        TextButton(onClick = { open = true }, modifier = modifier.fillMaxWidth()) { Text(PARENT_MODE_OPEN_LABEL) }
        return
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.take(20) },
            label = { Text("PIN, code or recovery code") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(PARENT_MODE_INPUT_TAG)
        )
        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = LocalOmniSemanticColors.current.warning)
        }
        Button(
            enabled = code.isNotBlank() && !checking,
            onClick = {
                checking = true
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) { ParentModeManager.unlock(context, code) }
                    checking = false
                    code = ""
                    if (outcome.authorized) {
                        confirmParentMode(context)
                        onStarted()
                    } else {
                        error = outcome.message
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(PARENT_MODE_START_LABEL) }
        ParentModeHint()
    }
}

@Composable
internal fun ParentModeHint() {
    Text(
        "Pauses all limits. ${ParentModeManager.HOW_IT_ENDS}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** Notifications may be off, so starting says so once in a way that always shows. */
internal fun confirmParentMode(context: android.content.Context) {
    // The code is checked on a background thread, and a toast needs the main one.
    context.mainExecutor.execute {
        Toast.makeText(context, "Parent Mode is on until the phone locks.", Toast.LENGTH_LONG).show()
    }
}

/** The page behind the Quick Settings tile. */
@Composable
internal fun ParentEntryScreen(onDone: () -> Unit, onOpenApp: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var isOn by remember { mutableStateOf(ParentModeManager.isActive(context)) }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                if (isOn) "Parent Mode Is On" else "Parent Mode",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (isOn) {
                Text("Limits are paused. ${ParentModeManager.HOW_IT_ENDS}", textAlign = TextAlign.Center)
                Button(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { ParentModeManager.endNow(context) }
                            isOn = false
                            onDone()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("End Now") }
            } else {
                ParentModeEntry(onStarted = onDone, startOpen = true)
            }
            OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Close") }
            TextButton(onClick = onOpenApp) { Text("Open OmniGuard") }
        }
    }
}

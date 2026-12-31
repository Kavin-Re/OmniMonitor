package com.omnimonitor.app.feature.lockout

import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Intercepts Settings -> App Info -> Storage -> "Manage Space" so protected Quick PIN / TOTP
 * budgets and pairing secrets cannot be wiped without authorization.
 */
class GuardManageSpaceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val prefs = remember { DataPlanPreferences(applicationContext) }
            val settings by prefs.settings.collectAsState(initial = DataPlanSettings())
            val scope = rememberCoroutineScope()
            var code by remember { mutableStateOf("") }
            var status by remember { mutableStateOf<String?>(null) }

            OmniMonitorTheme(
                themeMode = settings.themeMode,
                useDynamicColor = settings.useDynamicColor
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text("Manage OmniGuard Space", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "This clears temporary files only. Time limits, the PIN and the pairing stay.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(16.dp))
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            label = { Text("PIN, code or recovery code") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                scope.launch {
                                    val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                    val hasGuard = ParentCommandEngine.hasLocalParentPin(applicationContext) ||
                                        withContext(Dispatchers.IO) { dao.getTotpConfig()?.enabled == true }
                                    var refusal: String? = null
                                    val authorized = if (!hasGuard) {
                                        true
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            TotpVerificationService.verifyWithPinOrTotp(
                                                applicationContext,
                                                dao,
                                                code,
                                                TrustedTimeClock.now().trustedUtcMs,
                                                SystemClock.elapsedRealtime()
                                            ).also { if (!it.authorized) refusal = it.message }.authorized
                                        }
                                    }
                                    if (!authorized) {
                                        code = ""
                                        status = refusal
                                        return@launch
                                    }
                                    withContext(Dispatchers.IO) {
                                        applicationContext.cacheDir.deleteRecursively()
                                    }
                                    status = "Temporary files are cleared."
                                }
                            }) { Text("Clear Cache Only") }
                            OutlinedButton(onClick = { finish() }) { Text("Cancel") }
                        }
                        status?.let {
                            Spacer(Modifier.height(10.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

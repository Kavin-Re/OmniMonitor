package com.omnimonitor.app.feature.lockout

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.ui.theme.OmniMonitorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LockedAppActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val ruleId = intent.getStringExtra(EXTRA_RULE_ID) ?: GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
        val pkgName = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: "unknown"
        val reason = intent.getStringExtra(EXTRA_REASON) ?: "Limit reached"
        val isMindfulPause = intent.getBooleanExtra(EXTRA_MINDFUL_PAUSE, false)

        setContent {
            val prefs = remember { com.omnimonitor.app.core.datastore.DataPlanPreferences(applicationContext) }
            val planSettings by prefs.settings.collectAsState(initial = com.omnimonitor.app.core.datastore.DataPlanSettings())
            OmniMonitorTheme(
                themeMode = planSettings.themeMode,
                useDynamicColor = planSettings.useDynamicColor
            ) {
                val scope = rememberCoroutineScope()
                var totpCode by remember { mutableStateOf("") }
                var feedback by remember { mutableStateOf<String?>(null) }
                var countdownSec by remember { mutableStateOf(if (isMindfulPause) 10 else 0) }

                androidx.compose.runtime.LaunchedEffect(isMindfulPause) {
                    while (countdownSec > 0) {
                        kotlinx.coroutines.delay(1_000L)
                        countdownSec--
                    }
                }

                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = if (isMindfulPause) "Take a Breath" else "App Restricted",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (isMindfulPause) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(pkgName, style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (isMindfulPause) "Wait ${countdownSec}s — still want to open this game?" else reason,
                            style = MaterialTheme.typography.bodyMedium
                        )

                        Spacer(Modifier.height(20.dp))
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (isMindfulPause) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            val home = Intent(Intent.ACTION_MAIN).apply {
                                                addCategory(Intent.CATEGORY_HOME)
                                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                            }
                                            startActivity(home)
                                            finish()
                                        }) { Text("Keep Focus (Go Home)") }
                                        OutlinedButton(
                                            enabled = countdownSec == 0,
                                            onClick = { finish() }
                                        ) {
                                            Text(if (countdownSec > 0) "Wait ${countdownSec}s" else "Continue Anyway")
                                        }
                                    }
                                } else {
                                    OutlinedTextField(
                                        value = totpCode,
                                        onValueChange = { totpCode = it },
                                        label = { Text("Enter TOTP or Recovery Code for 15m Pass") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (feedback != null) {
                                        Text(feedback!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            scope.launch {
                                                val dao = AppDatabase.getInstance(applicationContext).lockDao()
                                                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                                                val outcome = withContext(Dispatchers.IO) {
                                                    TotpVerificationService.verifyAndPersist(
                                                        dao, totpCode, nowUtc, SystemClock.elapsedRealtime()
                                                    )
                                                }
                                                if (outcome.authorized) {
                                                    val pass = TimedPassAndFriction.createTimedPass(ruleId, 15, nowUtc, "runtime")
                                                    withContext(Dispatchers.IO) { dao.upsertTimer(pass) }
                                                    finish()
                                                } else {
                                                    feedback = outcome.message
                                                }
                                            }
                                        }) {
                                            Text("Unlock 15m")
                                        }
                                        OutlinedButton(onClick = {
                                            val home = Intent(Intent.ACTION_MAIN).apply {
                                                addCategory(Intent.CATEGORY_HOME)
                                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                            }
                                            startActivity(home)
                                            finish()
                                        }) {
                                            Text("Go Home")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_RULE_ID = "extra_rule_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_MINDFUL_PAUSE = "extra_mindful_pause"
    }
}

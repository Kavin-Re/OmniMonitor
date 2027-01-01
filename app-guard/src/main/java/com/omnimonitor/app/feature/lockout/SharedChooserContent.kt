package com.omnimonitor.app.feature.lockout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** How long one visit may be planned. A plan as long as all the time that is left would be no plan. */
internal fun visitLengths(remainingMin: Int): List<Int> = listOf(5, 15, 30).filter { it < remainingMin }

/**
 * For apps that both parent and child use. This page belongs to the child: how long, open, or not now. Everything for the
 * parent is behind the one link below it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedChooserContent(
    pkgName: String,
    appLabel: String,
    remainingMin: Int,
    isResting: Boolean,
    onOpen: () -> Unit,
    onLeave: () -> Unit,
    onScanPass: () -> Unit,
    scanProblem: String? = null,
    onBrowseNormally: (() -> Unit)? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isResting || remainingMin <= 0) {
            onBrowseNormally?.let { UseBrowserNormallyButton(it, isMain = true) }
            if (onBrowseNormally == null) Button(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
            else OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Go Home") }
            AskForTime(appLabel, scanProblem, onScanPass)
            return@Column
        }
        val choices = visitLengths(remainingMin)
        var minutes by rememberSaveable(pkgName) { mutableStateOf(choices.lastOrNull { it <= 15 }) }
        var pauseSec by rememberSaveable(pkgName) { mutableIntStateOf(if (GameLockoutCoordinator.mindfulPauseEnabled) 5 else 0) }
        LaunchedEffect(pauseSec) {
            if (pauseSec > 0) {
                delay(1_000L)
                pauseSec -= 1
            }
        }
        if (choices.size > 1) {
            Text("How long this time?", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                choices.forEach { choice ->
                    FilterChip(selected = minutes == choice, onClick = { minutes = choice }, label = { Text("$choice min") })
                }
            }
        }
        // Equal buttons. A page that pushes one of them makes the choice for the child.
        OutlinedButton(
            enabled = pauseSec == 0,
            onClick = {
                SharedAppSessionManager.startChildCountedSession(targetKey = pkgName, intentionMinutes = minutes)
                onOpen()
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (pauseSec > 0) "Open in ${pauseSec}s" else minutes?.let { "Open for $it min" } ?: "Open") }
        onBrowseNormally?.let { UseBrowserNormallyButton(it, isMain = false) }
        OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Not Now") }
    }
}

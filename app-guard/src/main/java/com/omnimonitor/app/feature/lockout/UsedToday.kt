package com.omnimonitor.app.feature.lockout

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val SEE_WHEN_AND_WHERE = "See When & Where"

/** One line of the breakdown, for example "YouTube (Chrome)" with 15 minutes. */
internal data class UsedTodayLine(val name: String, val ms: Long)

/** The apps and websites with the most time, and the rest as one line, so that the lines add up to the total. */
internal fun UsageBreakdownReport.usedTodayLines(labelOf: (String) -> String, shown: Int = 3): List<UsedTodayLine> {
    val top = appSummaries.take(shown).map { app ->
        // "Chrome • youtube.com" is too long for a line. The browser alone tells that it was not the app.
        val place = app.whereLabel.substringBefore(" • ").takeUnless { it == "App" || it == "Count-Only" }
        val label = labelOf(app.packageName)
        // Limited websites are called "YouTube (Browser)" already.
        UsedTodayLine(if (place == null || label.endsWith(")")) label else "$label ($place)", app.totalMs)
    }
    val rest = appSummaries.drop(shown)
    return if (rest.isEmpty()) top else top + UsedTodayLine("${rest.size} more", rest.sumOf { it.totalMs })
}

/** Today's use counted by one rule. Null until it is loaded. */
@Composable
internal fun rememberUsedToday(ruleId: String, refreshKey: Any? = null): UsageBreakdownReport? {
    val context = LocalContext.current.applicationContext
    var report by remember(ruleId) { mutableStateOf<UsageBreakdownReport?>(null) }
    LaunchedEffect(ruleId, refreshKey) {
        report = withContext(Dispatchers.IO) {
            runCatching {
                val dao = AppDatabase.getInstance(context).lockDao()
                val rule = dao.getRule(ruleId) ?: GameLockoutCoordinator.ensureDefaultGamesPool(context)
                UsageSessionAggregator.today(dao, rule, TrustedTimeClock.now(context = context).trustedUtcMs)
            }.getOrNull()
        } ?: report
    }
    return report
}

/** Where today's time went. Shown before a parent gives more of it. */
@Composable
internal fun UsedToday(ruleId: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val report = rememberUsedToday(ruleId)
    var showsAll by rememberSaveable { mutableStateOf(false) }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val lines = remember(report) {
                report?.usedTodayLines({ GameLockoutCoordinator.getHumanAppLabel(context, it) })
            }
            Text(
                when {
                    lines == null -> "Used today"
                    lines.isEmpty() -> "Used today: nothing yet"
                    else -> "Used today: ${formatUsageDuration(report!!.totalMs)}"
                },
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold
            )
            lines?.forEach { line ->
                Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        line.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(formatUsageDuration(line.ms), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                }
            }
            TextButton(onClick = { showsAll = !showsAll }) { Text(SEE_WHEN_AND_WHERE) }
        }
    }
    // Over the current page, so that the parent comes back to the same step.
    if (showsAll) {
        Dialog(
            onDismissRequest = { showsAll = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                UsageTimeScreen(onBack = { showsAll = false }, modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing))
            }
        }
    }
}

/** The short stop before extra time is given on the Overview. */
@Composable
internal fun ExtraTimeReviewDialog(minutes: Int, ruleId: String, closedBy: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add ${minutesLabel(minutes)} Today?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                UsedToday(ruleId)
                Text(
                    closedBy?.let { "The time counts for today, but $it still keeps games closed." }
                        ?: "Only for today. Tomorrow's limit stays the same.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { Button(onClick = onConfirm) { Text("Add ${minutesLabel(minutes)}") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

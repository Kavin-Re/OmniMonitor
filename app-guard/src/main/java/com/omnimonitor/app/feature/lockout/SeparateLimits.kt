package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.ui.components.AppIconCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the parent chose in [SeparateLimitDialog]. [ruleId] is null for a new limit. */
internal data class SeparateLimitDraft(val ruleId: String?, val name: String, val minutes: Int, val packages: Set<String>)

internal object SeparateLimits {
    val MINUTES = listOf(10, 15, 20, 30, 45, 60)

    /** "Chess" or "Chess and 2 more", for a limit that got no name. */
    fun nameFor(labels: List<String>): String = when (labels.size) {
        0 -> "Separate limit"
        1 -> labels[0]
        else -> "${labels[0]} and ${labels.size - 1} more"
    }

    /** Saves the limit together with its apps, so that there is never one that limits nothing. */
    suspend fun save(context: Context, draft: SeparateLimitDraft) {
        if (draft.packages.isEmpty()) return
        val dao = AppDatabase.getInstance(context).lockDao()
        val existing = draft.ruleId?.let { dao.getRule(it) }
        val rule = if (existing == null) {
            GameLockoutCoordinator.createCustomRule(context, draft.name, draft.minutes)
        } else {
            existing.copy(
                name = draft.name, dailyBudgetMs = draft.minutes * 60_000L, updatedAtUtc = System.currentTimeMillis()
            ).also { dao.upsertRule(it) }
        }
        val before = dao.getMembersForRule(rule.ruleId).filter { !it.excluded }.mapTo(mutableSetOf()) { it.packageName }
        (draft.packages - before).forEach { GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, it, included = true) }
        (before - draft.packages).forEach { GameLockoutCoordinator.setAppPoolMembership(context, rule.ruleId, it, included = false) }
    }
}

/** Time and apps of one separate limit on one page. Nothing is saved before the button at the bottom. */
@Composable
internal fun SeparateLimitDialog(
    rule: LockRuleEntity?,
    members: Set<String>,
    /** Every app that can be limited, games first. Null while they are still being read. */
    apps: List<OtherApp>?,
    onSave: (SeparateLimitDraft) -> Unit,
    onDismiss: () -> Unit
) {
    var chosen by remember { mutableStateOf(members) }
    var minutes by remember { mutableIntStateOf(rule?.let { (it.dailyBudgetMs / 60_000L).toInt() } ?: 20) }
    var name by remember { mutableStateOf(rule?.name.orEmpty()) }
    var search by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (rule == null) "New Separate Limit" else "Change Separate Limit",
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionTitle("Time per day, for all chosen apps together")
                            MinuteChips((SeparateLimits.MINUTES + minutes).distinct().sorted(), minutes) { minutes = it }
                            OutlinedTextField(
                                value = name, onValueChange = { name = it.take(40) }, label = { Text("Name (optional)") },
                                singleLine = true, modifier = Modifier.fillMaxWidth()
                            )
                            SectionTitle(if (chosen.isEmpty()) "Choose the apps" else "Choose the apps • ${chosen.size} chosen")
                            OutlinedTextField(
                                value = search, onValueChange = { search = it }, label = { Text("Search apps") },
                                singleLine = true, modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    val query = search.trim()
                    // The apps of a saved limit are on top when it opens. The order then stays, so nothing jumps under the finger.
                    val shown = apps.orEmpty().sortedBy { it.packageName !in members }
                        .filter { query.isEmpty() || it.label.contains(query, ignoreCase = true) }
                    if (shown.isEmpty()) item {
                        Text(if (apps == null) "Loading apps…" else "No app found.", style = MaterialTheme.typography.bodyMedium)
                    }
                    items(shown, key = { it.packageName }) { app ->
                        PickRow(app, app.packageName in chosen) { on ->
                            chosen = if (on) chosen + app.packageName else chosen - app.packageName
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(
                        enabled = chosen.isNotEmpty(),
                        onClick = {
                            val labels = apps.orEmpty().filter { it.packageName in chosen }.map { it.label }
                            onSave(SeparateLimitDraft(rule?.ruleId, name.trim().ifEmpty { SeparateLimits.nameFor(labels) }, minutes, chosen))
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            when (chosen.size) {
                                0 -> "Choose at Least One App"
                                1 -> "Save: ${minutesLabel(minutes)} for 1 App"
                                else -> "Save: ${minutesLabel(minutes)} for ${chosen.size} Apps"
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })

@Composable
private fun PickRow(app: OtherApp, checked: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var icon by remember(app.packageName) { mutableStateOf(AppIconCache.getCached("${app.packageName}:mono=false")) }
    LaunchedEffect(app.packageName) { icon = AppIconCache.loadIcon(context, app.packageName) }
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AppBadge(app.label, icon?.asImageBitmap())
        Text(app.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Checkbox(checked = checked, onCheckedChange = null)
    }
}

/** Every app that may get a limit of its own: games first, then the others, each by name. */
internal suspend fun limitableApps(context: Context): List<OtherApp> = withContext(Dispatchers.IO) {
    val games = GameLockoutCoordinator.discoverInstalledGames(context).map { OtherApp(it.packageName, it.label) }.sortedBy { it.label.lowercase() }
    (games + findOtherApps(context)).distinctBy { it.packageName }
}

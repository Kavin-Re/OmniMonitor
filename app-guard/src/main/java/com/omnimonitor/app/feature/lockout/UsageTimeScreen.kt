package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.ui.components.AppIconCache
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val REFRESH_MS = 30_000L
private const val SESSIONS_SHOWN = 12

internal fun formatUsageDuration(ms: Long): String {
    val minutes = ms / 60_000L
    return when {
        minutes < 1L -> "<1m"
        minutes < 60L -> "${minutes}m"
        minutes % 60L == 0L -> "${minutes / 60L}h"
        else -> "${minutes / 60L}h ${minutes % 60L}m"
    }
}

/** All places an app was used in, the longest first. */
internal fun UsageBreakdownReport.placesOf(packageName: String): String =
    sessions.filter { it.packageName == packageName }
        .groupBy { it.whereLabel }
        .entries.sortedByDescending { (_, blocks) -> blocks.sumOf { it.durationMs } }
        .joinToString(", ") { it.key }

/** Loads the last seven days and keeps today up to date while the screen is open. Null until the first load. */
@Composable
private fun rememberUsageDays(): List<UsageDay>? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var days by remember { mutableStateOf<List<UsageDay>?>(null) }
    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                days = withContext(Dispatchers.IO) {
                    runCatching {
                        val rule = GameLockoutCoordinator.ensureDefaultGamesPool(context)
                        val now = TrustedTimeClock.now(context = context).trustedUtcMs
                        UsageSessionAggregator.recentDays(AppDatabase.getInstance(context).lockDao(), rule, now)
                    }.getOrNull()
                } ?: days
                delay(REFRESH_MS)
            }
        }
    }
    return days
}

/** "How Time Was Spent": which apps, when and where, for each of the last seven days. */
@Composable
internal fun UsageTimeScreen(onBack: () -> Unit, modifier: Modifier = Modifier, showIcons: Boolean = true) {
    BackHandler(onBack = onBack)
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Text(
                "How Time Was Spent",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp).semantics { heading() }
            )
        }
        val days = rememberUsageDays()
        if (days == null) {
            Text("Loading…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
        } else {
            UsageTimeContent(days, showIcons = showIcons)
        }
    }
}

@Composable
internal fun UsageTimeContent(days: List<UsageDay>, modifier: Modifier = Modifier, showIcons: Boolean = true) {
    if (days.isEmpty()) return
    // Kept as a date, so that the choice does not slip by a day when a new one begins. Null follows today.
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var showAll by rememberSaveable(chosen) { mutableStateOf(false) }
    val today = days.first()
    val day = days.firstOrNull { it.date.toString() == chosen } ?: today

    LazyColumn(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            GroupedSection {
                DaySwitcher(days, day.date) { chosen = it.takeIf { date -> date != today.date }?.toString() }
                DaySummary(day, isToday = day == today)
            }
        }
        if (day.report.sessions.isEmpty()) {
            item {
                GroupedSection {
                    Text(
                        if (day == today) "Nothing yet today. Games and limited apps appear here as they are used."
                        else "No limited app was used on this day.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            item { GroupedSection(title = "Apps") { day.report.appSummaries.forEach { AppUsageRow(it, day.report, showIcons) } } }
            item {
                GroupedSection(title = "When & Where") {
                    DayTimeline(day)
                    val sessions = day.report.sessions
                    (if (showAll) sessions else sessions.take(SESSIONS_SHOWN)).forEach { SessionRow(it) }
                    if (sessions.size > SESSIONS_SHOWN) {
                        TextButton(onClick = { showAll = !showAll }) {
                            Text(if (showAll) "Show fewer" else "Show all ${sessions.size} sessions")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DaySwitcher(days: List<UsageDay>, selected: LocalDate, onSelect: (LocalDate) -> Unit) {
    val longest = days.maxOf { it.report.totalMs }.coerceAtLeast(1L)
    val locale = Locale.getDefault()
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        days.asReversed().forEach { day ->
            val isSelected = day.date == selected
            val isToday = day.date == days.first().date
            val name = if (isToday) "Today" else day.date.format(DateTimeFormatter.ofPattern("EEEE d MMMM", locale))
            val barColor = MaterialTheme.colorScheme.primary.copy(alpha = if (isSelected) 1f else 0.4f)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.small)
                    .background(if (isSelected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface)
                    .selectable(selected = isSelected, role = Role.Tab) { onSelect(day.date) }
                    .semantics { contentDescription = "$name, ${spokenTotal(day)}" }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Canvas(Modifier.width(16.dp).height(44.dp)) {
                    val share = day.report.totalMs.toFloat() / longest
                    val barHeight = if (day.report.totalMs == 0L) 2.dp.toPx() else (size.height * share).coerceAtLeast(6.dp.toPx())
                    drawRoundRect(
                        barColor, Offset(0f, size.height - barHeight), Size(size.width, barHeight),
                        CornerRadius(minOf(4.dp.toPx(), barHeight / 2))
                    )
                }
                val weight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                Text(
                    day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale),
                    style = MaterialTheme.typography.labelSmall, fontWeight = weight, maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics { }
                )
                Text(
                    day.date.dayOfMonth.toString(),
                    style = MaterialTheme.typography.labelSmall, fontWeight = weight, maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics { }
                )
            }
        }
    }
}

private fun spokenTotal(day: UsageDay): String =
    if (day.report.totalMs == 0L) "no use" else formatUsageDuration(day.report.totalMs)

@Composable
private fun DaySummary(day: UsageDay, isToday: Boolean) {
    val report = day.report
    Column {
        Text(
            if (isToday) "Today" else day.date.format(DateTimeFormatter.ofPattern("EEEE, d MMM", Locale.getDefault())),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            if (report.totalMs == 0L) "0m" else formatUsageDuration(report.totalMs),
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.SemiBold
        )
        if (report.sessions.isNotEmpty()) {
            Text(
                "${counted(report.appSummaries.size, "app")} • ${counted(report.sessions.size, "session")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun counted(count: Int, what: String) = if (count == 1) "1 $what" else "$count ${what}s"

@Composable
private fun rememberAppLabel(packageName: String): String {
    val context = LocalContext.current
    return remember(packageName) { GameLockoutCoordinator.getHumanAppLabel(context, packageName) }
}

/** Without [showIcons] a letter stands for the app, because the picture of a game invites a child to open it. */
@Composable
private fun AppUsageRow(app: AppTimeSummary, report: UsageBreakdownReport, showIcons: Boolean) {
    val context = LocalContext.current
    val label = rememberAppLabel(app.packageName)
    var icon by remember(app.packageName) { mutableStateOf(AppIconCache.getCached("${app.packageName}:mono=false")) }
    LaunchedEffect(app.packageName) { icon = AppIconCache.loadIcon(context, app.packageName) }
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AppBadge(label, icon?.asImageBitmap()?.takeIf { showIcons })
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Text(formatUsageDuration(app.totalMs), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            }
            LinearProgressIndicator(
                progress = { app.shareFraction },
                modifier = Modifier.fillMaxWidth().height(4.dp).clearAndSetSemantics { }
            )
            SmallText("${report.placesOf(app.packageName)} • ${counted(app.sessionCount, "session")}")
        }
    }
}

@Composable
private fun SmallText(text: String) = Text(
    text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines = 2, overflow = TextOverflow.Ellipsis
)

/** The whole day as one line, so that evenings and long stretches stand out. The rows below give the exact times. */
@Composable
private fun ColumnScope.DayTimeline(day: UsageDay) {
    val context = LocalContext.current
    val color = MaterialTheme.colorScheme.primary
    val length = (day.endUtcMs - day.startUtcMs).coerceAtLeast(1L)
    val spoken = day.report.byTimeOfDayMs.entries.joinToString { "${it.key} ${formatUsageDuration(it.value)}" }
    Box(
        Modifier.fillMaxWidth().height(24.dp).clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .semantics { contentDescription = "Use over the day: $spoken" }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            day.report.sessions.forEach { block ->
                val from = ((block.startUtcMs - day.startUtcMs).toFloat() / length).coerceIn(0f, 1f)
                val to = ((block.endUtcMs - day.startUtcMs).toFloat() / length).coerceIn(0f, 1f)
                val width = ((to - from) * size.width).coerceAtLeast(3.dp.toPx())
                val left = (from * size.width).coerceAtMost(size.width - width)
                drawRoundRect(color, Offset(left, 0f), Size(width, size.height), CornerRadius(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.SpaceBetween) {
        listOf(0L, 1L, 2L).forEach { SmallText(clockTime(context, day.startUtcMs + length * it / 2)) }
    }
}

/** Follows the 12 or 24 hour setting of the phone. */
private fun clockTime(context: Context, utcMs: Long): String = DateFormat.getTimeFormat(context).format(Date(utcMs))

@Composable
private fun SessionRow(session: UsageSessionBlock) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${clockTime(context, session.startUtcMs)} – ${clockTime(context, session.endUtcMs)}",
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium
            )
            SmallText("${rememberAppLabel(session.packageName)} • ${session.whereLabel}")
        }
        StatusPill(formatUsageDuration(session.durationMs), tone = StatusTone.INFO)
    }
}

/** The way into [UsageTimeScreen] from the overview. */
@Composable
internal fun UsageTimeCard(report: UsageBreakdownReport?, showIcons: Boolean = true, openButton: @Composable () -> Unit) {
    GroupedSection(title = "How Time Was Spent") {
        val top = report?.appSummaries.orEmpty().take(3)
        if (top.isEmpty()) SmallText("Nothing yet today.")
        top.forEach { AppUsageRow(it, report!!, showIcons) }
        openButton()
    }
}

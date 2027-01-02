package com.omnimonitor.app.feature.lockout

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Everything the big card at the top needs, read at one moment. */
internal data class TimeToday(
    val status: GuardStatus,
    val usedMs: Long,
    val allowedMs: Long,
    val extraMinutes: Int,
    val weekendOnly: Boolean,
    val nowUtc: Long
) {
    val leftMs: Long get() = (allowedMs - usedMs).coerceAtLeast(0L)
    val fractionLeft: Float get() = if (allowedMs <= 0L) 0f else (leftMs.toFloat() / allowedMs).coerceIn(0f, 1f)

    /** Games stay closed for another reason than the time, so extra minutes alone open nothing. */
    val closedBy: String?
        get() = when (status) {
            is GuardStatus.NightQuiet -> "Night Quiet"
            is GuardStatus.Study, is GuardStatus.StudySprint -> "study time"
            is GuardStatus.Break -> "the short break"
            is GuardStatus.LockedByParent -> "your pause"
            else -> null
        }

    companion object {
        suspend fun load(context: Context): TimeToday {
            val nowUtc = TrustedTimeClock.now(context = context).trustedUtcMs
            val (status, rule, usedMs) = GuardStatusResolver.load(context, nowUtc)
            val allowance = GrantsLedger.allowance(context, rule, nowUtc)
            return TimeToday(status, usedMs, allowance.effectiveBudgetMs, allowance.extraMinutes, rule.weekendOnly, nowUtc)
        }
    }
}

/** What the card says. The parent reads whether limits work, the child what is possible now. */
internal data class TimeHeroText(val pill: String, val tone: StatusTone, val headline: String, val detail: String)

internal fun TimeToday.heroText(forChild: Boolean, zone: ZoneId = ZoneId.systemDefault()): TimeHeroText {
    fun clock(utc: Long) = GuardStatusResolver.formatUntilClock(utc, zone)
    fun opens(utc: Long?) = LockExplanation("", "", utc).opensAgain(nowUtc, zone)
    val used = usedMs / 60_000L
    val allowed = allowedMs / 60_000L
    val extra = if (extraMinutes > 0) " (with ${extraMinutes}m extra)" else ""
    val usage = if (allowed <= 0L) "${used}m used today" else "${used}m used of ${allowed}m today$extra"
    val left = "${formatUsageDuration(leftMs)} left"
    val limitsOn = if (weekendOnly) "Weekends only" else "Limits on"
    return when (val s = status) {
        GuardStatus.Paused ->
            if (forChild) TimeHeroText("Open", StatusTone.GOOD, "No limits right now", "${used}m used today")
            else TimeHeroText("Limits off", StatusTone.WARNING, "Nothing is limited", "${used}m used today")
        is GuardStatus.ParentMode ->
            TimeHeroText("Parent Mode", StatusTone.INFO, "Limits are paused", s.untilUtc?.let { "Until the phone locks, at ${clock(it)} at the latest." } ?: "Until the phone locks.")
        is GuardStatus.LockedByParent ->
            TimeHeroText(
                if (forChild) "Paused by parent" else "Paused",
                StatusTone.INFO,
                if (forChild) "A parent paused games for now" else "You paused games",
                if (forChild) "${opens(s.untilUtc)} $usage · $left" else opens(s.untilUtc)
            )
        is GuardStatus.StudySprint -> TimeHeroText("Study time", StatusTone.INFO, "Games wait until ${clock(s.untilUtc)}", usage)
        is GuardStatus.Study -> TimeHeroText("Study time", StatusTone.INFO, "Games wait until ${clock(s.untilUtc)}", usage)
        is GuardStatus.NightQuiet -> TimeHeroText("Night Quiet", StatusTone.INFO, "Games open at ${clock(s.untilUtc)}", usage)
        is GuardStatus.Break -> TimeHeroText("Short break", StatusTone.INFO, "Games open at ${clock(s.untilUtc)}", usage)
        is GuardStatus.Pass -> TimeHeroText("Quick Pass", StatusTone.GOOD, "Everything is open until ${clock(s.untilUtc)}", usage)
        is GuardStatus.SaveGrace -> TimeHeroText("Almost done", if (forChild) StatusTone.INFO else StatusTone.WARNING, "${formatUsageDuration(s.leftMs)} left to save", usage)
        is GuardStatus.Exhausted -> when {
            s.nonePlanned -> TimeHeroText(if (forChild) "Rest day" else limitsOn, StatusTone.INFO, "No play time today", opens(s.untilUtc))
            forChild -> TimeHeroText("All done", StatusTone.INFO, "That's all for today", "${opens(s.untilUtc)} $usage.")
            else -> TimeHeroText(limitsOn, StatusTone.GOOD, "No time left today", "${opens(s.untilUtc)} $usage.")
        }
        is GuardStatus.Available -> TimeHeroText(
            if (forChild) "Ready" else limitsOn, StatusTone.GOOD, left, usage
        )
    }
}

private const val REFRESH_MS = 5_000L

/** Read again every few seconds while the screen is open, and at once when [refreshKey] changes. */
@Composable
internal fun rememberTimeToday(refreshKey: Any?): TimeToday? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var today by remember { mutableStateOf<TimeToday?>(null) }
    LaunchedEffect(context, lifecycle, refreshKey) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                withContext(ScreenWork.dispatcher) { runCatching { TimeToday.load(context) }.getOrNull() }?.let { today = it }
                delay(REFRESH_MS)
            }
        }
    }
    return today
}

/** The one-second look: are limits on, and how much time is left? */
@Composable
internal fun TimeHero(today: TimeToday?, forChild: Boolean, modifier: Modifier = Modifier, footer: @Composable () -> Unit = {}) {
    val text = today?.heroText(forChild)
    val sem = LocalOmniSemanticColors.current
    val isOff = today?.status == GuardStatus.Paused
    val fraction = if (isOff) 1f else today?.fractionLeft ?: 0f
    val color = when {
        isOff -> MaterialTheme.colorScheme.outline
        // For a child one color at every length. Orange would say "hurry".
        fraction <= 0.25f && !forChild -> sem.warning
        else -> sem.good
    }
    val ringSize = if (forChild) 148.dp else 92.dp
    val ring: @Composable () -> Unit = {
        TimeRing(
            fraction = fraction,
            color = color,
            // Said in words next to it, so a screen reader does not hear the number twice.
            label = when {
                today == null -> "…"
                isOff -> "Off"
                today.leftMs <= 0L -> "0m"
                else -> formatUsageDuration(today.leftMs)
            },
            large = forChild,
            modifier = Modifier.size(ringSize)
        )
    }
    val words: @Composable (Alignment.Horizontal) -> Unit = { align ->
        Column(horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusPill(text = text?.pill ?: "Checking…", tone = text?.tone ?: StatusTone.MUTED)
            Text(text?.headline.orEmpty(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                text?.detail.orEmpty(), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    com.omnimonitor.app.ui.components.GroupedSection(modifier = modifier) {
        if (forChild) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                ring()
                words(Alignment.CenterHorizontally)
            }
        } else {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                ring()
                Box(Modifier.weight(1f)) { words(Alignment.Start) }
            }
        }
        footer()
    }
}

@Composable
private fun TimeRing(fraction: Float, color: Color, label: String, large: Boolean, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Box(modifier.clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val width = (if (large) 12.dp else 8.dp).toPx()
            val stroke = Stroke(width = width, cap = StrokeCap.Round)
            val corner = Offset(width / 2, width / 2)
            val arc = Size(size.width - width, size.height - width)
            drawArc(track, 0f, 360f, useCenter = false, topLeft = corner, size = arc, style = stroke)
            if (fraction > 0f) drawArc(color, -90f, 360f * fraction, useCenter = false, topLeft = corner, size = arc, style = stroke)
        }
        Text(
            label, fontWeight = FontWeight.Bold, maxLines = 1,
            style = if (large) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleMedium
        )
    }
}

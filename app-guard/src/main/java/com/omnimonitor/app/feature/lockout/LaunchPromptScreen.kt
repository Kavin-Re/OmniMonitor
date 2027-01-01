package com.omnimonitor.app.feature.lockout

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.ui.components.GroupedSection
import com.omnimonitor.app.ui.components.StatusPill
import com.omnimonitor.app.ui.components.StatusTone
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import com.omnimonitor.app.ui.theme.OmniMotion

internal const val BROWSE_NORMALLY_LABEL = "Use Browser Normally"

/** For a limited website: the browser itself is not limited, so there is a way on that is not the home screen. */
@Composable
internal fun UseBrowserNormallyButton(onClick: () -> Unit, isMain: Boolean) {
    val label: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(BROWSE_NORMALLY_LABEL)
            Text("Opens a new tab. No game time is used.", style = MaterialTheme.typography.labelSmall)
        }
    }
    if (isMain) Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) { label() }
    else OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { label() }
}

/** What is left of the daily limit, as the launch dialog says it. */
internal data class TimeLeft(val remainingMin: Int, val budgetMin: Int) {
    private val shownBudget = maxOf(budgetMin, remainingMin, 1)
    val fraction: Float = (remainingMin.toFloat() / shownBudget).coerceIn(0f, 1f)
    val short: String = if (remainingMin < 1) "<1m" else "${remainingMin}m"
    val ofLimit: String = "of your ${shownBudget}m today"
    val tone: StatusTone = when {
        fraction <= 0.25f -> StatusTone.WARNING
        else -> StatusTone.GOOD
    }
    val spoken: String = when {
        remainingMin < 1 -> "Less than 1 minute"
        remainingMin == 1 -> "1 minute"
        else -> "$remainingMin minutes"
    } + " left of your $shownBudget minutes today"
}

/** Shown once when a game is opened: how much time is left, and a calm way out. */
@Composable
internal fun LaunchPromptScreen(
    appLabel: String,
    appIcon: ImageBitmap?,
    timeLeft: TimeLeft,
    onNotNow: () -> Unit,
    onPlay: () -> Unit,
    breakAfterMin: Int = 0,
    breakMin: Int = 0,
    onBrowseNormally: (() -> Unit)? = null,
    parentEntry: @Composable () -> Unit = {}
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            StatusPill(text = "Before You Play", tone = StatusTone.INFO)
            Spacer(Modifier.height(20.dp))
            TimeLeftRing(timeLeft)
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppBadge(appLabel, appIcon)
                Text(
                    text = appLabel,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "The clock starts when you play." + when {
                    breakAfterMin <= 0 || breakMin <= 0 -> ""
                    else -> " A $breakMin-minute break comes after ${if (breakAfterMin == 1) "1 minute" else "$breakAfterMin minutes"}."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(22.dp))
            GroupedSection(modifier = Modifier.widthIn(max = 480.dp)) {
                // Two equal choices. A dialog that pushes one of them invites the other.
                OutlinedButton(onClick = onPlay, modifier = Modifier.fillMaxWidth()) { Text("Play (${timeLeft.short} left)") }
                onBrowseNormally?.let { UseBrowserNormallyButton(it, isMain = false) }
                OutlinedButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth()) { Text("Not Now") }
                parentEntry()
            }
        }
    }
}

@Composable
private fun TimeLeftRing(timeLeft: TimeLeft) {
    val sem = LocalOmniSemanticColors.current
    val color = when (timeLeft.tone) {
        StatusTone.WARNING -> sem.warning
        else -> sem.good
    }
    val track = MaterialTheme.colorScheme.surfaceVariant
    val shown = remember { Animatable(1f) }
    LaunchedEffect(timeLeft) { shown.animateTo(timeLeft.fraction, OmniMotion.effectsSpring) }
    Box(
        modifier = Modifier.size(176.dp).clearAndSetSemantics { contentDescription = timeLeft.spoken },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val width = 12.dp.toPx()
            val stroke = Stroke(width = width, cap = StrokeCap.Round)
            val corner = Offset(width / 2, width / 2)
            val arc = Size(size.width - width, size.height - width)
            drawArc(track, 0f, 360f, useCenter = false, topLeft = corner, size = arc, style = stroke)
            if (shown.value > 0f) {
                drawArc(color, -90f, 360f * shown.value, useCenter = false, topLeft = corner, size = arc, style = stroke)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 24.dp)) {
            Text(timeLeft.short, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(
                text = timeLeft.ofLimit,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
internal fun AppBadge(label: String, icon: ImageBitmap?) {
    if (icon != null) {
        Image(icon, contentDescription = null, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
        return
    }
    Box(
        modifier = Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label.take(1).uppercase(),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.clearAndSetSemantics { }
        )
    }
}

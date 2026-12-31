package com.omnimonitor.app.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.FormatUtils
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class StatusTone { GOOD, WARNING, CRITICAL, INFO, MUTED }

@Composable
fun StatusPill(
    text: String,
    tone: StatusTone = StatusTone.INFO,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    contentDescription: String? = null
) {
    val sem = LocalOmniSemanticColors.current
    val (bg, fg) = when (tone) {
        StatusTone.GOOD -> sem.goodContainer to sem.good
        StatusTone.WARNING -> sem.warningContainer to sem.warning
        StatusTone.CRITICAL -> sem.criticalContainer to sem.critical
        StatusTone.INFO -> sem.infoContainer to sem.info
        StatusTone.MUTED -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val pillModifier = if (contentDescription != null) {
        modifier.semantics(mergeDescendants = true) { this.contentDescription = contentDescription }
    } else {
        modifier
    }
    Surface(
        modifier = pillModifier,
        shape = RoundedCornerShape(50),
        color = bg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = text,
                color = fg,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun HeroMetricCard(
    title: String,
    value: String,
    subtitle: String? = null,
    pillText: String? = null,
    pillTone: StatusTone = StatusTone.GOOD,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (pillText != null) {
                        StatusPill(text = pillText, tone = pillTone)
                    }
                }
                Text(
                    text = value,
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(12.dp))
                trailing()
            }
        }
    }
}

@Composable
fun BentoTile(
    title: String,
    value: String,
    subtitle: String,
    icon: ImageVector,
    tone: StatusTone = StatusTone.INFO,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sem = LocalOmniSemanticColors.current
    val tint = when (tone) {
        StatusTone.GOOD -> sem.good
        StatusTone.WARNING -> sem.warning
        StatusTone.CRITICAL -> sem.critical
        StatusTone.INFO -> sem.info
        StatusTone.MUTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier
            .clickable(onClick = onClick)
            .semantics { contentDescription = "$title: $value. $subtitle" },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun GroupedSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth().animateContentSize(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content
            )
        }
    }
}

@Composable
fun OmniEmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(24.dp)
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SegmentedPillTabs(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    // Equal widths cut names off when there are many tabs or the text is large.
    val scrollable = tabs.size > 4 || LocalDensity.current.fontScale > 1.15f
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (scrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tabs.forEachIndexed { idx, label ->
                val selected = idx == selectedIndex
                val intoView = remember { BringIntoViewRequester() }
                if (scrollable && selected) {
                    LaunchedEffect(Unit) {
                        withFrameNanos { } // The row has no size before its first frame.
                        intoView.bringIntoView()
                    }
                }
                Surface(
                    modifier = Modifier
                        .then(if (scrollable) Modifier else Modifier.weight(1f))
                        .bringIntoViewRequester(intoView)
                        .clip(RoundedCornerShape(50))
                        .selectable(selected = selected, role = Role.Tab) { onSelect(idx) },
                    shape = RoundedCornerShape(50),
                    color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(vertical = 8.dp, horizontal = if (scrollable) 14.dp else 6.dp)
                    )
                }
            }
        }
    }
}

/** One sentence for TalkBack, which cannot read a canvas. */
internal fun chartSummary(title: String, values: List<Float>, unit: String = ""): String {
    val finite = values.filter { it.isFinite() }
    if (finite.isEmpty()) return "$title: no samples yet."
    fun show(value: Float) = "${"%.1f".format(value)} ${unit.trim()}".trim()
    return "$title: minimum ${show(finite.min())}, maximum ${show(finite.max())}, latest ${show(finite.last())}."
}

data class ProChartPoint(
    val value: Float,
    val label: String
)

@Composable
fun ProLineChart(
    points: List<ProChartPoint>,
    unit: String = "",
    lineColor: Color = MaterialTheme.colorScheme.primary,
    modifier: Modifier = Modifier.fillMaxWidth().height(170.dp)
) {
    if (points.isEmpty()) {
        Text(
            text = "No samples recorded yet.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    val haptic = LocalHapticFeedback.current
    var selectedIndex by remember(points) { mutableIntStateOf(points.lastIndex) }
    val minVal = points.minOf { it.value }
    val maxVal = points.maxOf { it.value }
    val span = (maxVal - minVal).takeIf { it > 0.001f } ?: 1f
    val outline = MaterialTheme.colorScheme.outlineVariant
    val summary = chartSummary("Line chart", points.map { it.value }, unit)
    val activePoint = points[selectedIndex.coerceIn(0, points.lastIndex)]

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${activePoint.label} • ${"%.1f".format(activePoint.value)} $unit".trim(),
                style = MaterialTheme.typography.labelLarge,
                color = lineColor
            )
            Text(
                text = "Min ${"%.1f".format(minVal)} / Max ${"%.1f".format(maxVal)} $unit".trim(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Canvas(
            modifier = modifier
                .chartSemantics(summary, points.size, selectedIndex, { "${points[it].label}: ${"%.1f".format(points[it].value)} $unit".trim() }) { selectedIndex = it }
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .pointerInput(points) {
                    detectTapGestures { offset ->
                        val idx = ((offset.x / size.width.coerceAtLeast(1)) * (points.size - 1))
                            .roundToInt().coerceIn(0, points.lastIndex)
                        if (idx != selectedIndex) {
                            selectedIndex = idx
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
                .pointerInput(points) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val idx = ((change.position.x / size.width.coerceAtLeast(1)) * (points.size - 1))
                            .roundToInt().coerceIn(0, points.lastIndex)
                        if (idx != selectedIndex) {
                            selectedIndex = idx
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
        ) {
            val padH = 14.dp.toPx()
            val padV = 14.dp.toPx()
            val w = (size.width - padH * 2).coerceAtLeast(1f)
            val h = (size.height - padV * 2).coerceAtLeast(1f)

            // 3 subtle horizontal gridlines
            for (g in 0..2) {
                val gy = padV + h * (g / 2f)
                drawLine(
                    color = outline.copy(alpha = 0.6f),
                    start = Offset(padH, gy),
                    end = Offset(padH + w, gy),
                    strokeWidth = 1.dp.toPx()
                )
            }

            val coords = points.mapIndexed { idx, p ->
                val x = if (points.size == 1) padH + w / 2f else padH + (idx.toFloat() / (points.size - 1)) * w
                val y = padV + h - ((p.value - minVal) / span) * h
                Offset(x, y)
            }

            if (coords.size >= 2) {
                val linePath = Path().apply {
                    moveTo(coords.first().x, coords.first().y)
                    for (i in 1 until coords.size) {
                        lineTo(coords[i].x, coords[i].y)
                    }
                }
                val fillPath = Path().apply {
                    addPath(linePath)
                    lineTo(coords.last().x, padV + h)
                    lineTo(coords.first().x, padV + h)
                    close()
                }
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(lineColor.copy(alpha = 0.28f), lineColor.copy(alpha = 0.0f)),
                        startY = padV,
                        endY = padV + h
                    )
                )
                drawPath(
                    path = linePath,
                    color = lineColor,
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            val sel = coords[selectedIndex.coerceIn(0, coords.lastIndex)]
            drawLine(
                color = lineColor.copy(alpha = 0.45f),
                start = Offset(sel.x, padV),
                end = Offset(sel.x, padV + h),
                strokeWidth = 1.dp.toPx()
            )
            drawCircle(color = lineColor, radius = 5.dp.toPx(), center = sel)
        }
    }
}

data class TreemapInput(
    val id: String,
    val label: String,
    val sizeBytes: Long,
    val color: Color = Color(0xFF4F8CC9)
)

data class TreemapRect(
    val item: TreemapInput,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
)

/**
 * Bruls-Huizing-van Wijk squarified treemap layout over [0, totalWidth] x [0, totalHeight].
 */
fun computeSquarifiedLayout(
    items: List<TreemapInput>,
    totalWidth: Float,
    totalHeight: Float
): List<TreemapRect> {
    if (items.isEmpty() || totalWidth <= 0f || totalHeight <= 0f) return emptyList()
    val positive = items.filter { it.sizeBytes > 0L }.sortedByDescending { it.sizeBytes }
    if (positive.isEmpty()) return emptyList()

    val totalValue = positive.sumOf { it.sizeBytes }.toDouble()
    val totalArea = totalWidth.toDouble() * totalHeight.toDouble()
    val scaled = positive.map { it to (it.sizeBytes.toDouble() / totalValue) * totalArea }

    val result = mutableListOf<TreemapRect>()
    var rx = 0f
    var ry = 0f
    var rw = totalWidth
    var rh = totalHeight

    var i = 0
    while (i < scaled.size) {
        val horizontal = rw >= rh
        val side = if (horizontal) rh.toDouble() else rw.toDouble()
        if (side <= 0.0) break

        val row = mutableListOf<Pair<TreemapInput, Double>>()
        row.add(scaled[i])
        var rowSum = scaled[i].second
        var bestWorst = worstAspect(row.map { it.second }, rowSum, side)
        i++

        while (i < scaled.size) {
            val candidate = scaled[i]
            val newSum = rowSum + candidate.second
            val candidateWorst = worstAspect(row.map { it.second } + candidate.second, newSum, side)
            if (candidateWorst <= bestWorst) {
                row.add(candidate)
                rowSum = newSum
                bestWorst = candidateWorst
                i++
            } else {
                break
            }
        }

        val thickness = (rowSum / side).toFloat()
        var offset = 0f
        for ((item, area) in row) {
            val length = (area / thickness.coerceAtLeast(0.0001f)).toFloat()
            if (horizontal) {
                result.add(TreemapRect(item, rx, ry + offset, thickness, length))
                offset += length
            } else {
                result.add(TreemapRect(item, rx + offset, ry, length, thickness))
                offset += length
            }
        }
        if (horizontal) {
            rx += thickness
            rw = (rw - thickness).coerceAtLeast(0f)
        } else {
            ry += thickness
            rh = (rh - thickness).coerceAtLeast(0f)
        }
    }
    return result
}

private fun worstAspect(areas: List<Double>, sum: Double, side: Double): Double {
    if (areas.isEmpty() || sum <= 0.0 || side <= 0.0) return Double.MAX_VALUE
    val s2 = side * side
    val sum2 = sum * sum
    var worst = 0.0
    for (a in areas) {
        if (a <= 0.0) continue
        val r1 = (s2 * a) / sum2
        val r2 = sum2 / (s2 * a)
        worst = max(worst, max(r1, r2))
    }
    return worst
}

@Composable
fun SquarifiedTreemap(
    items: List<TreemapInput>,
    onSelect: (TreemapInput) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth().height(220.dp)
) {
    if (items.isEmpty()) {
        Text(
            text = "No storage items to visualize.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val rects = remember(items, widthPx, heightPx) {
            computeSquarifiedLayout(items, widthPx, heightPx)
        }
        val gapPx = with(density) { 2.dp.toPx() }
        rects.forEach { rect ->
            val wDp = with(density) { (rect.width - gapPx).coerceAtLeast(1f).toDp() }
            val hDp = with(density) { (rect.height - gapPx).coerceAtLeast(1f).toDp() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(rect.x.roundToInt(), rect.y.roundToInt()) }
                    .size(wDp, hDp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(rect.item.color.copy(alpha = 0.85f))
                    .clickable { onSelect(rect.item) }
                    .semantics { contentDescription = "${rect.item.label}, ${FormatUtils.formatBytes(rect.item.sizeBytes)}" }
                    .padding(6.dp)
            ) {
                if (wDp > 48.dp && hDp > 28.dp) {
                    Text(
                        text = rect.item.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

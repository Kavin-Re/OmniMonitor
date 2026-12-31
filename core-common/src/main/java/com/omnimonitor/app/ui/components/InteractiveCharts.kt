package com.omnimonitor.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

data class ChartPoint(
    val label: String,
    val value: Float
)

@Composable
fun ScrubbableLineChart(
    title: String,
    points: List<ChartPoint>,
    unit: String = "",
    lineColor: Color = MaterialTheme.colorScheme.primary,
    modifier: Modifier = Modifier
) {
    var selectedIdx by remember(points) { mutableIntStateOf(-1) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, fontWeight = FontWeight.SemiBold)
            val active = points.getOrNull(selectedIdx) ?: points.lastOrNull()
            if (active != null) {
                Text(
                    text = "${active.label}: ${"%.1f".format(active.value)}$unit",
                    style = MaterialTheme.typography.bodySmall,
                    color = lineColor
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        val summary = chartSummary(title, points.map { it.value }, unit)
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .semantics { contentDescription = summary }
                .pointerInput(points) {
                    detectHorizontalDragGestures(
                        onDragEnd = { },
                        onHorizontalDrag = { change, _ ->
                            if (points.isNotEmpty() && size.width > 0) {
                                val fraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                selectedIdx = kotlin.math.round(fraction * (points.size - 1)).toInt()
                                    .coerceIn(0, points.lastIndex)
                            }
                        }
                    )
                }
        ) {
            val finitePoints = points.filter { it.value.isFinite() }
            if (finitePoints.isEmpty()) return@Canvas
            if (finitePoints.size == 1) {
                val cy = size.height * 0.5f
                drawLine(lineColor.copy(alpha = 0.35f), Offset(0f, cy), Offset(size.width, cy), strokeWidth = 2f)
                drawCircle(lineColor, radius = 8f, center = Offset(size.width * 0.5f, cy))
                return@Canvas
            }
            val maxVal = (finitePoints.maxOf { it.value }).coerceAtLeast(1f)
            val minVal = finitePoints.minOf { it.value }
            val span = (maxVal - minVal).coerceAtLeast(1f)
            val stepX = size.width / (finitePoints.size - 1).toFloat()

            val path = Path()
            finitePoints.forEachIndexed { idx, pt ->
                val x = idx * stepX
                val y = size.height - ((pt.value - minVal) / span) * (size.height * 0.85f) - size.height * 0.08f
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path = path, color = lineColor, style = Stroke(width = 4f))

            if (selectedIdx in finitePoints.indices) {
                val x = selectedIdx * stepX
                val y = size.height - ((finitePoints[selectedIdx].value - minVal) / span) * (size.height * 0.85f) - size.height * 0.08f
                drawLine(Color.Gray.copy(alpha = 0.5f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
                drawCircle(lineColor, radius = 8f, center = Offset(x, y))
            }
        }
    }
}

data class TreemapNode(
    val id: String,
    val label: String,
    val sizeBytes: Long,
    val children: List<TreemapNode> = emptyList()
)

@Composable
fun TapToZoomTreemap(
    root: TreemapNode,
    modifier: Modifier = Modifier
) {
    var stack by remember(root) { mutableStateOf(listOf(root)) }
    val current = stack.last()
    val total = current.children.sumOf { it.sizeBytes }.coerceAtLeast(1L)

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stack.joinToString(" / ") { it.label },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (stack.size > 1) {
                TextButton(onClick = { stack = stack.dropLast(1) }) {
                    Text("Zoom Out")
                }
            }
        }

        val palette = remember {
            listOf(
                Color(0xFF1565C0),
                Color(0xFF2E7D32),
                Color(0xFFC65102),
                Color(0xFF6A1B9A),
                Color(0xFF006978)
            )
        }
        val sortedChildren = remember(current) {
            current.children.sortedByDescending { it.sizeBytes }.take(8)
        }
        sortedChildren.forEachIndexed { idx, child ->
            val pct = (child.sizeBytes * 100.0 / total)
            val mb = child.sizeBytes / (1024.0 * 1024.0)
            Box(
                modifier = Modifier
                    .fillMaxWidth((pct.toFloat() / 100f).coerceIn(0.25f, 1f))
                    .background(palette[idx % palette.size].copy(alpha = 0.95f), RoundedCornerShape(8.dp))
                    .clickable(enabled = child.children.isNotEmpty()) {
                        stack = stack + child
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "${child.label} (${"%.1f".format(mb)} MB • ${"%.1f".format(pct)}%)" +
                        if (child.children.isNotEmpty()) " →" else "",
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

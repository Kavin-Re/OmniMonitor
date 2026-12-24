package com.omnimonitor.app.ui

import androidx.compose.ui.graphics.Color
import com.omnimonitor.app.ui.components.TreemapInput
import com.omnimonitor.app.ui.components.computeSquarifiedLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SquarifiedTreemapTest {

    @Test
    fun `empty and zero-byte inputs return empty layout`() {
        assertTrue(computeSquarifiedLayout(emptyList(), 100f, 100f).isEmpty())
        assertTrue(
            computeSquarifiedLayout(
                listOf(TreemapInput("a", "Empty", 0L, Color.Blue)),
                100f,
                100f
            ).isEmpty()
        )
    }

    @Test
    fun `squarified layout conserves total area and stays within bounds`() {
        val items = listOf(
            TreemapInput("1", "Video", 600L, Color.Red),
            TreemapInput("2", "Photos", 300L, Color.Green),
            TreemapInput("3", "Docs", 100L, Color.Blue),
            TreemapInput("4", "Cache", 50L, Color.Yellow)
        )
        val w = 400f
        val h = 200f
        val rects = computeSquarifiedLayout(items, w, h)
        assertEquals(4, rects.size)

        val totalRectArea = rects.sumOf { (it.width * it.height).toDouble() }
        assertEquals((w * h).toDouble(), totalRectArea, 1.0)

        rects.forEach { r ->
            assertTrue(r.x >= -0.01f && r.y >= -0.01f)
            assertTrue(r.x + r.width <= w + 0.5f)
            assertTrue(r.y + r.height <= h + 0.5f)
            assertTrue(r.width > 0f && r.height > 0f)
        }
    }
}

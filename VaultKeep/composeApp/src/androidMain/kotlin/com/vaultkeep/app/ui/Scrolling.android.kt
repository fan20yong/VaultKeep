package com.vaultkeep.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope

// Read positions during drawing only. Touch events stay with the list.
@Composable
internal actual fun PositionBar(state: LazyListState, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier.width(4.dp)) {
        if (!state.canScrollForward && !state.canScrollBackward) return@Canvas
        val layout = state.layoutInfo
        val first = layout.visibleItemsInfo.firstOrNull() ?: return@Canvas
        val last = layout.visibleItemsInfo.last()
        val start = first.index + ((layout.viewportStartOffset - first.offset).toFloat() /
            first.size.coerceAtLeast(1)).coerceIn(0f, 1f)
        val end = last.index + ((layout.viewportEndOffset - last.offset).toFloat() /
            last.size.coerceAtLeast(1)).coerceIn(0f, 1f)
        val count = layout.totalItemsCount.coerceAtLeast(1)
        val visible = (end - start).coerceIn(0f, count.toFloat())
        val progress = when {
            !state.canScrollBackward -> 0f
            !state.canScrollForward -> 1f
            else -> start / (count - visible).coerceAtLeast(0.001f)
        }
        indicator(color, visible / count, progress)
    }
}

@Composable
internal actual fun PositionBar(state: ScrollState, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier.width(4.dp)) {
        val range = state.maxValue
        if (range <= 0 || range == Int.MAX_VALUE) return@Canvas
        val viewport = state.viewportSize.toFloat()
        indicator(color, viewport / (viewport + range), state.value.toFloat() / range)
    }
}

private fun DrawScope.indicator(color: Color, fraction: Float, progress: Float) {
    val height = (size.height * fraction).coerceAtLeast(22.dp.toPx()).coerceAtMost(size.height)
    drawRoundRect(color.copy(alpha = 0.5f), Offset(0f, (size.height - height) * progress.coerceIn(0f, 1f)),
        Size(size.width, height), CornerRadius(size.width / 2))
}

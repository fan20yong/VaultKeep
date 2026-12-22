package com.vaultkeep.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.material3.MaterialTheme

@Composable
internal actual fun PositionBar(state: LazyListState, modifier: Modifier) {
    if (state.canScrollForward || state.canScrollBackward) {
        DesktopBar(rememberScrollbarAdapter(state), modifier)
    }
}

@Composable
internal actual fun PositionBar(state: ScrollState, modifier: Modifier) {
    if (state.canScrollForward || state.canScrollBackward) {
        DesktopBar(rememberScrollbarAdapter(state), modifier)
    }
}

@Composable
private fun DesktopBar(adapter: ScrollbarAdapter, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    VerticalScrollbar(
        adapter = adapter,
        modifier = modifier.background(colors.onSurfaceVariant.copy(alpha = 0.08f), shape),
        style = ScrollbarStyle(
            minimalHeight = 32.dp,
            thickness = 8.dp,
            shape = shape,
            hoverDurationMillis = 120,
            unhoverColor = colors.primary.copy(alpha = 0.42f),
            hoverColor = colors.primary.copy(alpha = 0.88f)
        )
    )
}

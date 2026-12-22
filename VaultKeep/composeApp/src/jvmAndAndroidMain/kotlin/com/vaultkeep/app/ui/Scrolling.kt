package com.vaultkeep.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment

@Composable
internal expect fun PositionBar(state: LazyListState, modifier: Modifier)

@Composable
internal expect fun PositionBar(state: ScrollState, modifier: Modifier)

// Desktop scrollbars need a draggable gutter. Phone indicators use the outer margin.
internal val listGutter: androidx.compose.ui.unit.Dp
    @Composable get() = if (mobileLayout) 0.dp else 14.dp

@Composable
internal fun ScrollableList(
    modifier: Modifier,
    verticalArrangement: Arrangement.Vertical,
    contentPadding: PaddingValues = PaddingValues(),
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit
) {
    Box(modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(end = listGutter),
            state = state,
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement,
            content = content
        )
        PositionBar(state, Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            .then(if (mobileLayout) Modifier.offset(x = 7.dp) else Modifier))
    }
}

@Composable
internal fun ScrollablePage(
    verticalArrangement: Arrangement.Vertical,
    content: @Composable ColumnScope.() -> Unit
) {
    val state = rememberScrollState()
    val mobile = mobileLayout
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(state).padding(
                if (mobile) PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                else PaddingValues(start = 16.dp, end = 22.dp, top = 16.dp, bottom = 16.dp)
            ),
            verticalArrangement = verticalArrangement,
            content = content
        )
        PositionBar(state, Modifier.align(Alignment.CenterEnd).padding(end = if (mobile) 3.dp else 6.dp, top = 12.dp, bottom = 12.dp).fillMaxHeight())
    }
}

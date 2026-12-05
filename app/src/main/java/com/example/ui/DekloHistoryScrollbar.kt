package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import kotlin.math.roundToInt

@Composable
fun DekloHistoryScrollbar(state: LazyListState, total: Int, modifier: Modifier) {
    if (total <= 5) return
    val count by rememberUpdatedState(total)
    val thumbHeight = 48.dp
    val thumbPixels = with(LocalDensity.current) { thumbHeight.toPx() }
    var height by remember { mutableFloatStateOf(0f) }
    var draggedOffset by remember { mutableFloatStateOf(Float.NaN) }
    val limit = (height - thumbPixels).coerceAtLeast(0f)
    val listOffset = when {
        !state.canScrollForward -> limit
        else -> limit * state.firstVisibleItemIndex.coerceIn(0, total - 1) / (total - 1)
    }
    val currentOffset by rememberUpdatedState(listOffset)
    val thumbOffset = if (draggedOffset.isNaN()) listOffset else draggedOffset.coerceIn(0f, limit)
    Box(
        modifier.width(24.dp).onSizeChanged { height = it.height.toFloat() }
            .pointerInput(state, thumbPixels) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val maxOffset = (size.height - thumbPixels).coerceAtLeast(0f)
                    if (maxOffset == 0f || down.position.y !in currentOffset..(currentOffset + thumbPixels)) {
                        return@awaitEachGesture
                    }
                    val grabOffset = down.position.y - currentOffset
                    var lastIndex = -1
                    down.consume()
                    draggedOffset = currentOffset
                    try {
                        verticalDrag(down.id) { change ->
                            val available = (size.height - thumbPixels).coerceAtLeast(1f)
                            draggedOffset = (change.position.y - grabOffset).coerceIn(0f, available)
                            val index = (draggedOffset / available * (count - 1)).roundToInt()
                            if (index != lastIndex) {
                                state.requestScrollToItem(index)
                                lastIndex = index
                            }
                            change.consume()
                        }
                    } finally {
                        draggedOffset = Float.NaN
                    }
                }
            },
        contentAlignment = Alignment.TopEnd
    ) {
        if (limit > 0f) {
            val active = !draggedOffset.isNaN()
            Box(
                Modifier.offset { IntOffset(0, thumbOffset.roundToInt()) }.padding(end = 3.dp)
                    .size(if (active) 7.dp else 5.dp, thumbHeight)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = if (active || state.isScrollInProgress) 1f else 0.35f), CircleShape)
            )
        }
    }
}

internal fun Modifier.historyTrack(state: LazyListState): Modifier = layout { measurable, constraints ->
    val info = state.layoutInfo
    val firstCard = info.visibleItemsInfo.firstOrNull { it.contentType == "history_item_card" }
    val height = firstCard?.let {
        (info.viewportEndOffset - it.offset.coerceAtLeast(info.viewportStartOffset))
            .coerceIn(0, constraints.maxHeight)
    } ?: 0
    val child = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
    layout(child.width, height) {
        if (height > 0) child.place(0, 0)
    }
}

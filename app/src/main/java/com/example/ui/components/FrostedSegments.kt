package com.example.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.draw.blur
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.rememberTextMeasurer
import kotlin.math.roundToInt

@Composable
private fun Modifier.railFrame(): Modifier {
    val colors = MaterialTheme.colorScheme
    return clip(CircleShape)
        .background(Brush.verticalGradient(listOf(colors.surfaceContainerHigh, colors.surfaceContainerLow)))
        .border(1.dp, lerp(colors.surfaceContainerLow, colors.scrim,
            if (colors.surfaceContainerLow.luminance() < 0.35f) 0.42f else 0.48f), CircleShape)
        .padding(4.dp)
}

/** Matte rail, tonal selection and restrained settling motion shared by fixed tab groups. */
@Composable
internal fun FrostedSegments(
    count: Int, selected: Int, onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier, tag: (Int) -> String = { "" },
    scrollableRail: Boolean = false,
    content: @Composable (Int, Boolean) -> Unit
) {
    if (count == 0) return
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val commit by rememberUpdatedState(onSelect)
    var drag by remember(count, selected, rtl) { mutableStateOf<Float?>(null) }
    val position by animateFloatAsState(
        targetValue = drag ?: selected.coerceIn(0, count - 1).toFloat(),
        animationSpec = if (drag != null) snap() else spring(dampingRatio = 0.94f, stiffness = 520f),
        label = "Tab position"
    )
    BoxWithConstraints(
        modifier.fillMaxWidth()
            .then(if (scrollableRail) Modifier else Modifier.railFrame())
            .pointerInput(count, selected, rtl, scrollableRail) {
                if (scrollableRail) return@pointerInput
                fun slot(x: Float): Float {
                    val fraction = x / size.width.coerceAtLeast(1)
                    return ((if (rtl) 1f - fraction else fraction) * count - 0.5f)
                        .coerceIn(0f, (count - 1).toFloat())
                }
                detectHorizontalDragGestures(
                    onDragStart = { drag = slot(it.x) },
                    onHorizontalDrag = { change, _ -> change.consume(); drag = slot(change.position.x) },
                    onDragEnd = {
                        val next = drag?.roundToInt()
                        drag = null
                        if (next != null && next != selected) commit(next)
                    },
                    onDragCancel = { drag = null }
                )
            }
    ) {
        val sources = remember(count) { List(count) { MutableInteractionSource() } }
        val pressed = sources.map { it.collectIsPressedAsState().value }.indexOf(true)
        val veil = if (pressed >= 0 || drag != null) 0.26f else 0.08f
        val width = maxWidth / count
        Box(Modifier.matchParentSize()) {
            Box(Modifier.offset(x = width * (drag ?: position)).width(width).fillMaxHeight()
                .clip(CircleShape).background(colors.primaryContainer)
                .border(1.dp, colors.primary.copy(alpha = 0.18f), CircleShape))
            Box(Modifier.offset(x = width * (drag ?: pressed.takeIf { it >= 0 }?.toFloat() ?: position))
                .width(width).fillMaxHeight().clip(CircleShape).padding(2.dp).blur(4.dp)
                .background(Brush.verticalGradient(listOf(colors.surface.copy(alpha = veil), Color.Transparent)), CircleShape))
        }
        Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            repeat(count) { index ->
                val labelTag = tag(index)
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape)
                    .then(if (scrollableRail && index == selected) Modifier.pointerInput(index, count, rtl) {
                        detectHorizontalDragGestures(
                            onDragStart = { drag = selected.toFloat() },
                            onHorizontalDrag = { change, delta ->
                                change.consume()
                                val step = delta / size.width.coerceAtLeast(1)
                                drag = ((drag ?: selected.toFloat()) + if (rtl) -step else step)
                                    .coerceIn(0f, (count - 1).toFloat())
                            },
                            onDragEnd = {
                                val next = drag?.roundToInt()
                                drag = null
                                if (next != null && next != selected) commit(next)
                            },
                            onDragCancel = { drag = null }
                        )
                    } else Modifier)
                    .selectable(interactionSource = sources[index], indication = null, selected = index == selected, role = Role.Tab, onClick = { commit(index) })
                    .then(if (labelTag.isEmpty()) Modifier else Modifier.testTag(labelTag)),
                    contentAlignment = Alignment.Center
                ) { content(index, index == (drag?.roundToInt() ?: selected)) }
            }
        }
    }
}

private val capsuleFontSize = 11.sp

@Composable
internal fun CapsuleLabel(text: String, modifier: Modifier = Modifier) {
    androidx.compose.material3.Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium.copy(fontSize = capsuleFontSize),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        softWrap = false
    )
}

@Composable
internal fun LabeledCapsules(labels: List<String>, selected: Int, onSelect: (Int) -> Unit,
                            modifier: Modifier = Modifier, iconAndGap: Dp = 0.dp,
                            tag: (Int) -> String = { "" }, content: @Composable (Int, Boolean) -> Unit) {
    if (labels.isEmpty()) return
    val scroll = rememberScrollState()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium.copy(fontSize = capsuleFontSize)
    val longest = labels.maxOf { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width }
    val cell = with(density) { longest.toDp() } + iconAndGap + 14.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewport = maxWidth
        val rail = maxOf(viewport, cell * labels.size + 8.dp)
        LaunchedEffect(selected, rail, viewport) {
            val slot = (rail - 8.dp) / labels.size
            val target = with(density) { (4.dp + slot * (selected + 0.5f) - viewport / 2).roundToPx() }
            scroll.animateScrollTo(target.coerceIn(0, scroll.maxValue))
        }
        if (rail > viewport) {
            Box(Modifier.fillMaxWidth().railFrame().clip(CircleShape).horizontalScroll(scroll)) {
                FrostedSegments(labels.size, selected, onSelect, Modifier.width(rail - 8.dp), tag, true, content)
            }
        } else {
            FrostedSegments(labels.size, selected, onSelect, tag = tag, content = content)
        }
    }
}

@Composable
internal fun TableCapsules(labels: List<String>, selected: Int, onSelect: (Int) -> Unit,
                          tag: (Int) -> String = { "" }) {
    LabeledCapsules(labels, selected, onSelect, Modifier.padding(horizontal = 16.dp), tag = tag) { i, _ ->
        CapsuleLabel(labels[i])
    }
}

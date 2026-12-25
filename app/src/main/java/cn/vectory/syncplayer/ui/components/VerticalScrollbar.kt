package cn.vectory.syncplayer.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.theme.LocalExtendedColors
import cn.vectory.syncplayer.ui.theme.MotionTokens
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private data class ThumbInfo(val offset: Float, val size: Float)

private data class ScrollMetrics(
    val totalItemsCount: Int,
    val visibleItemsCount: Int,
    val viewportHeight: Int,
    val firstIndex: Int,
    val firstOffsetPx: Float,
    val firstSizePx: Float,
)

/**
 * Compute the scrollbar thumb size for a given [ratio] of visible-to-total items and a
 * track [viewport] height (in px).
 *
 * Guards the degenerate case where the viewport is smaller than the 40px minimum: a naive
 * `coerceIn(40f, viewport)` throws [IllegalArgumentException] when `minimumValue > maximumValue`.
 * The minimum is clamped to the viewport so the thumb never exceeds the track (and never throws).
 *
 * Extracted as a pure, testable function — the three scrollbar variants share this exact math.
 */
internal fun computeThumbSize(ratio: Float, viewport: Float): Float {
    val minimumThumb = minOf(40f, viewport)
    return (ratio * viewport).coerceIn(minimumThumb, viewport)
}

private fun computeThumbInfo(metrics: ScrollMetrics): ThumbInfo {
    if (metrics.totalItemsCount == 0 || metrics.viewportHeight == 0) {
        return ThumbInfo(0f, 0f)
    }
    val progress = if (metrics.totalItemsCount > 1) {
        // Coerce size to >= 1 BEFORE negating, then clamp final progress to 0..1.
        val coercedSize = metrics.firstSizePx.coerceAtLeast(1f)
        val partial = metrics.firstOffsetPx / -coercedSize
        ((metrics.firstIndex.toFloat() + partial) / (metrics.totalItemsCount - 1).toFloat())
            .coerceIn(0f, 1f)
    } else {
        0f
    }
    val ratio = metrics.visibleItemsCount.toFloat() / metrics.totalItemsCount.toFloat()
    val viewport = metrics.viewportHeight.toFloat()
    val tSize = computeThumbSize(ratio, viewport)
    val tOffset = (progress * (viewport - tSize)).coerceAtLeast(0f)
    return ThumbInfo(tOffset, tSize)
}

private suspend fun LazyListState.scrollToIndex(progress: Float) {
    val total = layoutInfo.totalItemsCount
    if (total > 0) {
        scrollToItem((progress * (total - 1)).toInt().coerceIn(0, total - 1))
    }
}

private suspend fun LazyGridState.scrollToIndex(progress: Float) {
    val total = layoutInfo.totalItemsCount
    if (total > 0) {
        scrollToItem((progress * (total - 1)).toInt().coerceIn(0, total - 1))
    }
}

private suspend fun LazyStaggeredGridState.scrollToIndex(progress: Float) {
    val total = layoutInfo.totalItemsCount
    if (total > 0) {
        scrollToItem((progress * (total - 1)).toInt().coerceIn(0, total - 1))
    }
}

@Composable
private fun Modifier.scrollbarDrag(
    key: Any,
    isRtl: Boolean,
    scrollToProgress: suspend (Float) -> Unit,
): Modifier {
    val scope = rememberCoroutineScope()
    val currentScrollToProgress by rememberUpdatedState(scrollToProgress)
    return pointerInput(key, isRtl) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val touchWidthPx = 16.dp.toPx()
            val inTrack = if (isRtl) down.position.x <= touchWidthPx else down.position.x >= size.width - touchWidthPx
            if (inTrack) {
                down.consume()
                val viewport = size.height.toFloat().coerceAtLeast(1f)
                val initialProgress = (down.position.y / viewport).coerceIn(0f, 1f)
                var lastProgress = initialProgress
                // AND-075: bound the queue to one pending scroll — each move
                // event replaces the stale pending job instead of piling
                // scrolls up behind the scroll mutex at ~60/s.
                var scrollJob: Job? = scope.launch { currentScrollToProgress(initialProgress) }
                do {
                    val event = awaitPointerEvent()
                    val change = event.changes.first()
                    change.consume()
                    val dragProgress = (change.position.y / viewport).coerceIn(0f, 1f)
                    if (abs(dragProgress - lastProgress) > 0.001f) {
                        lastProgress = dragProgress
                        scrollJob?.cancel()
                        scrollJob = scope.launch { currentScrollToProgress(dragProgress) }
                    }
                } while (change.pressed)
            }
        }
    }
}

@Composable
private fun Modifier.sharedVerticalScrollbar(
    key: Any,
    isScrollable: Boolean,
    isScrolling: Boolean,
    thumbInfo: ThumbInfo,
    width: Dp,
    color: Color,
    scrollToProgress: suspend (Float) -> Unit,
): Modifier {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scrollbarAlpha = remember { Animatable(0f) }
    var hasScrolled by remember { mutableStateOf(false) }

    LaunchedEffect(isScrolling, isScrollable) {
        if (isScrolling && isScrollable) {
            hasScrolled = true
            scrollbarAlpha.snapTo(1f)
        } else if (hasScrolled && scrollbarAlpha.value > 0f) {
            delay(MotionTokens.ScrollbarHoldMs)
            scrollbarAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(MotionTokens.ScrollbarFadeMs, easing = MotionTokens.StandardEasing),
            )
        }
    }

    val currentThumbInfo by rememberUpdatedState(thumbInfo)
    return scrollbarDrag(key = key, isRtl = isRtl, scrollToProgress = scrollToProgress)
        .drawWithContent {
            drawContent()
            val alpha = scrollbarAlpha.value
            val thumb = currentThumbInfo
            if (alpha > 0.01f && thumb.size > 0f) {
                val w = width.toPx()
                val x = if (isRtl) 2f else this.size.width - w - 2f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, thumb.offset),
                    size = Size(w, thumb.size),
                    cornerRadius = CornerRadius(w / 2f),
                    alpha = alpha * 0.7f,
                )
            }
        }
}

@Composable
fun Modifier.verticalScrollbar(
    state: LazyListState,
    width: Dp = 4.dp,
    color: Color = LocalExtendedColors.current.scrollbarColor
): Modifier {
    val isScrollable by remember(state) {
        derivedStateOf { state.layoutInfo.visibleItemsInfo.size < state.layoutInfo.totalItemsCount }
    }
    val isScrolling by remember(state) { derivedStateOf { state.isScrollInProgress } }
    val thumbInfo by remember(state) {
        derivedStateOf {
            val layoutInfo = state.layoutInfo
            val first = layoutInfo.visibleItemsInfo.firstOrNull()
            computeThumbInfo(
                ScrollMetrics(
                    totalItemsCount = layoutInfo.totalItemsCount,
                    visibleItemsCount = layoutInfo.visibleItemsInfo.size,
                    viewportHeight = layoutInfo.viewportSize.height,
                    firstIndex = first?.index ?: 0,
                    firstOffsetPx = first?.offset?.toFloat() ?: 0f,
                    firstSizePx = first?.size?.toFloat() ?: 1f,
                )
            )
        }
    }
    return sharedVerticalScrollbar(
        key = state,
        isScrollable = isScrollable,
        isScrolling = isScrolling,
        thumbInfo = thumbInfo,
        width = width,
        color = color,
        scrollToProgress = { state.scrollToIndex(it) },
    )
}

@Composable
fun Modifier.gridVerticalScrollbar(
    state: LazyGridState,
    width: Dp = 4.dp,
    color: Color = LocalExtendedColors.current.scrollbarColor
): Modifier {
    val isScrollable by remember(state) {
        derivedStateOf { state.layoutInfo.visibleItemsInfo.size < state.layoutInfo.totalItemsCount }
    }
    val isScrolling by remember(state) { derivedStateOf { state.isScrollInProgress } }
    val thumbInfo by remember(state) {
        derivedStateOf {
            val layoutInfo = state.layoutInfo
            val first = layoutInfo.visibleItemsInfo.firstOrNull()
            computeThumbInfo(
                ScrollMetrics(
                    totalItemsCount = layoutInfo.totalItemsCount,
                    visibleItemsCount = layoutInfo.visibleItemsInfo.size,
                    viewportHeight = layoutInfo.viewportSize.height,
                    firstIndex = first?.index ?: 0,
                    firstOffsetPx = first?.offset?.y?.toFloat() ?: 0f,
                    firstSizePx = first?.size?.height?.toFloat() ?: 1f,
                )
            )
        }
    }
    return sharedVerticalScrollbar(
        key = state,
        isScrollable = isScrollable,
        isScrolling = isScrolling,
        thumbInfo = thumbInfo,
        width = width,
        color = color,
        scrollToProgress = { state.scrollToIndex(it) },
    )
}

@Composable
fun Modifier.staggeredGridVerticalScrollbar(
    state: LazyStaggeredGridState,
    width: Dp = 4.dp,
    color: Color = LocalExtendedColors.current.scrollbarColor
): Modifier {
    val isScrollable by remember(state) {
        derivedStateOf { state.layoutInfo.visibleItemsInfo.size < state.layoutInfo.totalItemsCount }
    }
    val isScrolling by remember(state) { derivedStateOf { state.isScrollInProgress } }
    val thumbInfo by remember(state) {
        derivedStateOf {
            val layoutInfo = state.layoutInfo
            val first = layoutInfo.visibleItemsInfo.firstOrNull()
            computeThumbInfo(
                ScrollMetrics(
                    totalItemsCount = layoutInfo.totalItemsCount,
                    visibleItemsCount = layoutInfo.visibleItemsInfo.size,
                    viewportHeight = layoutInfo.viewportSize.height,
                    firstIndex = first?.index ?: 0,
                    firstOffsetPx = first?.offset?.y?.toFloat() ?: 0f,
                    firstSizePx = first?.size?.height?.toFloat() ?: 1f,
                )
            )
        }
    }
    return sharedVerticalScrollbar(
        key = state,
        isScrollable = isScrollable,
        isScrolling = isScrolling,
        thumbInfo = thumbInfo,
        width = width,
        color = color,
        scrollToProgress = { state.scrollToIndex(it) },
    )
}

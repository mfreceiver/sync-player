package cn.vectory.syncplayer.imageviewer

import android.annotation.SuppressLint
import android.view.ViewConfiguration
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.ui.theme.MotionTokens
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val PAGING_DISTANCE_DP = 60
private const val DISMISS_MINIMUM_DP = 96
private const val DOUBLE_TAP_DISTANCE_DP = 100

/** Gesture outcomes, each read at dispatch time so a stale pointer input never calls a stale lambda. */
@Stable
private class ViewerGestureCallbacks {
    var onSingleTap by mutableStateOf<() -> Unit>({})
    var onPrevious by mutableStateOf<() -> Boolean>({ false })
    var onNext by mutableStateOf<() -> Boolean>({ false })
    var onDismiss by mutableStateOf<() -> Unit>({})
    var onDoubleTap by mutableStateOf<(GesturePoint) -> Unit>({})
}

private class ViewerGestureLabels(
    val zoomIn: String,
    val zoomOut: String,
    val previous: String,
    val next: String,
    val controls: String,
    val noImage: String,
)

/**
 * The gesture surface. A single pointer pipeline drives zoom, paging and pull-to-dismiss, so the
 * gestures never race each other; [ImageViewerScreen] decides what a page flip or a dismiss means.
 * The pointer input is only recreated when the image request changes, hence the callback holder.
 */
@Composable
internal fun ZoomableImage(
    entity: VideoItemEntity?,
    request: ImageLoadRequest?,
    status: ImageLoadStatus,
    onLoadResult: (ImageLoadRequest, Boolean) -> Unit,
    controlsVisible: Boolean,
    onSingleTap: () -> Unit,
    onPrevious: () -> Boolean,
    onNext: () -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = key(request) { rememberCoroutineScope() }
    val decay = rememberSplineBasedDecay<Float>()
    val config = ViewConfiguration.get(LocalContext.current)
    val zoom = remember(request, decay) {
        ViewerZoom(
            scope = scope,
            decay = decay,
            zoomSpec = tween(MotionTokens.EmphasisMs, easing = MotionTokens.StandardEasing),
            settleSpec = tween(MotionTokens.StandardMs, easing = MotionTokens.StandardEasing),
        )
    }
    val viewport = remember { mutableStateOf(GestureSize(0f, 0f)) }
    val intrinsic = remember { mutableStateOf<GestureSize?>(null) }
    val callbacks = remember { ViewerGestureCallbacks() }
    val currentOnLoadResult by rememberUpdatedState(onLoadResult)
    val labels = ViewerGestureLabels(
        zoomIn = stringResource(R.string.image_viewer_zoom_in),
        zoomOut = stringResource(R.string.image_viewer_zoom_out),
        previous = stringResource(R.string.image_viewer_previous),
        next = stringResource(R.string.image_viewer_next),
        controls = stringResource(
            if (controlsVisible) R.string.image_viewer_hide_controls else R.string.image_viewer_show_controls
        ),
        noImage = stringResource(R.string.image_viewer_no_image),
    )
    fun geometry(): GestureGeometry = GestureGeometry.of(viewport.value, intrinsic.value)
    SideEffect {
        callbacks.onSingleTap = onSingleTap
        callbacks.onPrevious = onPrevious
        callbacks.onNext = onNext
        callbacks.onDismiss = onDismiss
        callbacks.onDoubleTap = { focal ->
            scope.launch { zoom.zoomTo(geometry().doubleTapTarget(zoom.current(), focal)) }
        }
    }
    fun zoomBy(factor: Float) {
        val current = zoom.current()
        scope.launch { zoom.zoomTo(geometry().anchoredZoom(current, geometry().center, current.scale * factor)) }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .onSizeChanged { viewport.value = GestureSize(it.width.toFloat(), it.height.toFloat()) }
            .viewerSemantics(
                hasImage = entity != null,
                ready = status == ImageLoadStatus.READY,
                zoom = zoom,
                labels = labels,
                zoomBy = ::zoomBy,
                onSingleTap = onSingleTap,
                onPrevious = onPrevious,
                onNext = onNext,
            )
            .pointerInput(zoom) { trackViewerGesture(zoom, callbacks, viewport, intrinsic, config) },
    ) {
        ViewerImageSlot(entity, request, status, zoom, currentOnLoadResult) { intrinsic.value = it }
    }
}

/** Read-screen access to the same four actions the touch gestures offer. */
@Composable
private fun Modifier.viewerSemantics(
    hasImage: Boolean,
    ready: Boolean,
    zoom: ViewerZoom,
    labels: ViewerGestureLabels,
    zoomBy: (Float) -> Unit,
    onSingleTap: () -> Unit,
    onPrevious: () -> Boolean,
    onNext: () -> Boolean,
): Modifier = semantics(mergeDescendants = true) {
    if (!hasImage) contentDescription = labels.noImage
    onClick(label = labels.controls) {
        onSingleTap()
        true
    }
    customActions = buildList {
        if (ready && zoom.scaleState.value < ImageViewerZoom.MaxScale) {
            add(CustomAccessibilityAction(labels.zoomIn) { zoomBy(ImageViewerZoom.AccessibilityFactor); true })
        }
        if (ready && zoom.scaleState.value > ImageViewerZoom.MinScale) {
            add(CustomAccessibilityAction(labels.zoomOut) { zoomBy(1f / ImageViewerZoom.AccessibilityFactor); true })
        }
        add(CustomAccessibilityAction(labels.previous) { onPrevious() })
        add(CustomAccessibilityAction(labels.next) { onNext() })
    }
}

/** The picture (or its load spinner); the FAILED state message is rendered by the screen. */
@Composable
private fun ViewerImageSlot(
    entity: VideoItemEntity?,
    request: ImageLoadRequest?,
    status: ImageLoadStatus,
    zoom: ViewerZoom,
    onLoadResult: (ImageLoadRequest, Boolean) -> Unit,
    onIntrinsic: (GestureSize) -> Unit,
) {
    if (entity != null && request != null && status != ImageLoadStatus.FAILED) {
        ViewerImage(entity, request, zoom, onLoadResult, onIntrinsic)
    }
    if (status == ImageLoadStatus.LOADING) {
        CircularProgressIndicator()
    }
}

@Composable
private fun ViewerImage(
    entity: VideoItemEntity,
    request: ImageLoadRequest,
    zoom: ViewerZoom,
    onLoadResult: (ImageLoadRequest, Boolean) -> Unit,
    onIntrinsic: (GestureSize) -> Unit,
) {
    val ctx = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    @SuppressLint("ConfigurationScreenWidthHeight")
    val widthPx = with(density) { configuration.screenWidthDp.dp.roundToPx() }
    @SuppressLint("ConfigurationScreenWidthHeight")
    val heightPx = with(density) { configuration.screenHeightDp.dp.roundToPx() }
    // key(request): every load gets its own AsyncImage instance, so a callback from the
    // previous image can never be attributed to the new request (rapid swipes where the
    // new bitmap arrives in the same frame).
    key(request) {
        AsyncImage(
            model = remember(ctx, request, widthPx, heightPx) {
                ImageRequest.Builder(ctx)
                    .data(MediaUris.mediaUri(request.imageId))
                    .setParameter("generation", request.generation)
                    .size(widthPx, heightPx)
                    .precision(Precision.AUTOMATIC)
                    .build()
            },
            onSuccess = { state ->
                onLoadResult(request, true)
                val intrinsicSize = state.painter.intrinsicSize
                onIntrinsic(GestureSize(intrinsicSize.width, intrinsicSize.height))
            },
            onError = { onLoadResult(request, false) },
            contentDescription = entity.fileName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val progress = (zoom.pullState.value / zoom.dismissDistance.floatValue).coerceIn(0f, 1f)
                    val shrink = 1f - ViewerGestureFeedback.PullScaleShrink * progress
                    val edgeResistance = ViewerGestureFeedback.EdgeDragResistance
                    scaleX = zoom.scaleState.value * shrink
                    scaleY = zoom.scaleState.value * shrink
                    alpha = 1f - ViewerGestureFeedback.PullAlphaFade * progress
                    translationX = zoom.offsetXState.value + zoom.edgeDragState.value * edgeResistance
                    translationY = zoom.offsetYState.value + zoom.pullState.value
                },
        )
    }
}

/** Distances and timeouts of the viewer gestures, resolved to pixels for the current density. */
private class GestureConfig(
    val touchSlop: Float,
    val pagingDistance: Float,
    val dismissMinimum: Float,
    val doubleTapDistance: Float,
    val doubleTapTimeoutMillis: Long,
    val platform: ViewConfiguration,
)

/** The state one pointer input session works on; recreated with the image request. */
private class GestureHost(
    val zoom: ViewerZoom,
    val viewport: MutableState<GestureSize>,
    val intrinsic: MutableState<GestureSize?>,
    val config: GestureConfig,
) {
    fun geometry() = GestureGeometry.of(viewport.value, intrinsic.value)

    fun thresholds() = GestureThresholds(
        touchSlop = config.touchSlop,
        pagingDistance = config.pagingDistance,
        dismissDistance = dismissDistance(viewport.value.height, config.dismissMinimum),
    )
}

/**
 * One pointer input session: every gesture (down → last pointer up) restarts from rest. Only the
 * raw waits run inside awaitPointerEventScope; everything between them is a plain coroutine, so
 * animation snaps and the double-tap timeout can suspend freely.
 */
private suspend fun PointerInputScope.trackViewerGesture(
    zoom: ViewerZoom,
    callbacks: ViewerGestureCallbacks,
    viewport: MutableState<GestureSize>,
    intrinsic: MutableState<GestureSize?>,
    config: ViewConfiguration,
) {
    val host = GestureHost(
        zoom = zoom,
        viewport = viewport,
        intrinsic = intrinsic,
        config = GestureConfig(
            platform = config,
            touchSlop = viewConfiguration.touchSlop,
            // AND-072: px→dp — 60px is ~20dp at 3x density (too easy to trigger).
            pagingDistance = PAGING_DISTANCE_DP.dp.toPx(),
            dismissMinimum = DISMISS_MINIMUM_DP.dp.toPx(),
            // Compose 1.12 dropped ViewConfiguration.doubleTapMinDistance (it was 100dp); keep the
            // historical window so two taps far apart are not one double tap.
            doubleTapDistance = DOUBLE_TAP_DISTANCE_DP.dp.toPx(),
            doubleTapTimeoutMillis = viewConfiguration.doubleTapTimeoutMillis,
        ),
    )
    while (true) {
        val first = awaitPointerEventScope { awaitFirstDown(requireUnconsumed = false) }
        val release = runGesture(host, first)
        dispatch(release.actions, host, callbacks)
        if (release.isTap) awaitTapResolution(host, callbacks, release.position)
    }
}

/**
 * Runs one gesture until the last pointer goes up (AND-058: never wait for the first pointer
 * specifically). Every change of every event is consumed, so no parent handler sees a leftover.
 */
private suspend fun PointerInputScope.runGesture(host: GestureHost, first: PointerInputChange): GestureRelease {
    val thresholds = host.thresholds()
    host.zoom.dismissDistance.floatValue = thresholds.dismissDistance
    val interrupted = host.zoom.takeOver()
    val geometry = host.geometry()
    val pipeline = ImageViewerGesturePipeline(geometry, thresholds, host.zoom.current())
    val tracker = VelocityTracker()
    tracker.addPointerInputChange(first)
    pipeline.start(first.id.value, GesturePoint(first.position.x, first.position.y))
    first.consume()
    while (true) {
        val event = awaitPointerEventScope { awaitPointerEvent() }
        event.changes.forEach { it.consume() }
        val pressed = event.changes
            .filter { it.pressed }
            .map { GestureSample(it.id.value, GesturePoint(it.position.x, it.position.y)) }
        val change = event.changes.singleOrNull()
        if (change == null) tracker.resetTracking() else tracker.addPointerInputChange(change)
        if (pressed.isEmpty()) {
            val release = pipeline.release()
            if (pipeline.lock == GestureLock.Pan && release.actions.isEmpty()) {
                host.zoom.fling(tracker.panVelocity(host.config.platform), geometry.bounds(pipeline.zoom.scale))
            }
            return if (interrupted) release.copy(isTap = false) else release
        }
        host.zoom.apply(pipeline.move(pressed))
    }
}

private fun VelocityTracker.panVelocity(config: ViewConfiguration): GesturePoint {
    val velocity = calculateVelocity()
    val max = config.scaledMaximumFlingVelocity.toFloat()
    fun bounded(speed: Float) =
        if (abs(speed) > config.scaledMinimumFlingVelocity) speed.coerceIn(-max, max) else 0f
    return GesturePoint(bounded(velocity.x), bounded(velocity.y))
}

/**
 * A tap is only announced once the double-tap window closes without a second tap, so a double
 * tap never toggles the controls first.
 */
private suspend fun PointerInputScope.awaitTapResolution(
    host: GestureHost,
    callbacks: ViewerGestureCallbacks,
    firstTap: GesturePoint,
) {
    val second = withTimeoutOrNull(host.config.doubleTapTimeoutMillis) {
        awaitPointerEventScope { awaitFirstDown(requireUnconsumed = false) }
    }
    if (second == null) {
        callbacks.onSingleTap()
        return
    }
    val release = runGesture(host, second)
    dispatch(release.actions, host, callbacks)
    val isDouble = release.isTap && isDoubleTap(firstTap, release.position, host.config.doubleTapDistance)
    if (isDouble) callbacks.onDoubleTap(release.position) else callbacks.onSingleTap()
}

private fun dispatch(actions: List<ViewerGestureAction>, host: GestureHost, callbacks: ViewerGestureCallbacks) {
    actions.forEach {
        when (it) {
            ViewerGestureAction.Previous -> callbacks.onPrevious()
            ViewerGestureAction.Next -> callbacks.onNext()
            ViewerGestureAction.Dismiss -> callbacks.onDismiss()
            ViewerGestureAction.Settle -> host.zoom.settle()
        }
    }
}

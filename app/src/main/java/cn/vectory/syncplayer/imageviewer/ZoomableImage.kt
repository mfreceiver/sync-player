package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged

@Suppress("LongParameterList", "LongMethod")
@Composable
internal fun ZoomableImage(
    window: ViewerWindow,
    controlsVisible: Boolean,
    onSingleTap: () -> Unit,
    onTurnCommitted: (PageTransition) -> Boolean,
    onBoundary: (PageDirection) -> Unit,
    onDismiss: () -> Unit,
    beginDecode: (ImageSlotKey, Int, Int, ImageRequestKind) -> ViewerDecodeKey?,
    completeDecode: (ViewerDecodeKey, Boolean, GestureSize?) -> Boolean,
    modifier: Modifier = Modifier,
) {
    var viewport by remember { mutableStateOf(GestureSize(0f, 0f)) }
    val geometry = remember(viewport, window.current.intrinsic) {
        GestureGeometry.of(viewport, window.current.intrinsic)
    }
    val coordinator = remember { ViewerPageCoordinator() }
    val currentWindow by rememberUpdatedState(window)
    val currentCommit by rememberUpdatedState(onTurnCommitted)
    lateinit var motion: ViewerMotionController
    motion = rememberViewerMotionController(viewport) { transition ->
        if (coordinator.complete(transition, currentWindow) { currentCommit(it) }) {
            motion.apply(ViewerTransform())
        } else {
            motion.returnToCenter()
        }
    }
    DisposableEffect(window.current.key) {
        coordinator.cancel()
        motion.apply(ViewerTransform())
        onDispose { coordinator.cancel() }
    }
    DisposableEffect(viewport) {
        onDispose { coordinator.cancel() }
    }
    fun requestTurn(direction: PageDirection): Boolean {
        val transition = coordinator.requestTurn(currentWindow, direction)
        return if (transition != null) {
            motion.turn(transition)
            true
        } else {
            onBoundary(direction)
            motion.returnToCenter()
            false
        }
    }
    fun dispatch(action: ViewerAction) {
        when (action) {
            ViewerAction.ToggleControls -> onSingleTap()
            is ViewerAction.DoubleTap -> motion.zoomTo(geometry.doubleTapTarget(motion.snapshot().zoom, action.point))
            is ViewerAction.Turn -> requestTurn(action.direction)
            is ViewerAction.Boundary -> {
                onBoundary(action.direction)
                motion.returnToCenter()
            }
            ViewerAction.Dismiss -> onDismiss()
            ViewerAction.Return -> {
                coordinator.cancel()
                motion.returnToCenter()
            }
            is ViewerAction.Glide -> motion.glide(action.velocity, geometry.bounds(motion.snapshot().zoom.scale))
        }
    }
    Box(modifier = modifier
        .onSizeChanged { viewport = GestureSize(it.width.toFloat(), it.height.toFloat()) }
        .viewerSemantics(window, controlsVisible, { motion.snapshot().zoom.scale }, onSingleTap, { factor ->
            val zoom = motion.snapshot().zoom
            motion.zoomTo(geometry.anchoredZoom(zoom, geometry.center, zoom.scale * factor))
        }, ::requestTurn)
        .viewerPointerInput(window, geometry, window.current.isDisplayReady(), motion, ::dispatch)) {
        ViewerImageSlots(window, viewport, motion::snapshot, beginDecode, completeDecode, Modifier.matchParentSize())
    }
}

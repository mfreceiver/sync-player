package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.gesture.Axis
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import cn.vectory.syncplayer.ui.gesture.PointerSample
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import kotlin.math.max

internal enum class ViewerPhase { Idle, Horizontal, VerticalPan, PullDismiss, Pinching, Suppressed }

internal data class ViewerGestureState(
    val phase: ViewerPhase = ViewerPhase.Idle,
    val transform: ViewerTransform = ViewerTransform(),
    val navigationAllowed: Boolean = true,
    val suppressTap: Boolean = false,
    val pullOriginY: Float = 0f,
    val pinchPointers: List<PointerSample> = emptyList(),
    val pinchPointerIds: Set<Long> = emptySet(),
)

internal data class ViewerGestureContext(
    val geometry: GestureGeometry,
    val ready: Boolean,
    val availability: PageAvailability,
    val thresholds: PageThresholds,
    val dismissDistancePx: Float,
    val pageVelocity: VelocityPx,
)

internal sealed interface ViewerAction {
    data object ToggleControls : ViewerAction
    data class DoubleTap(val point: GesturePoint) : ViewerAction
    data class Turn(val direction: PageDirection) : ViewerAction
    data class Boundary(val direction: PageDirection) : ViewerAction
    data object Dismiss : ViewerAction
    data object Return : ViewerAction
    data class Glide(val velocity: VelocityPx) : ViewerAction
}

internal data class ViewerGestureResult(val state: ViewerGestureState, val actions: List<ViewerAction>)

private const val REST_SCALE_TOLERANCE = 1.02f
private const val PINCH_POINTER_COUNT = 2

internal fun reduceViewerGesture(
    state: ViewerGestureState,
    event: GestureSignal,
    context: ViewerGestureContext,
): ViewerGestureResult = when (event) {
    is GestureSignal.DragStart -> startDrag(state, event, context)
    is GestureSignal.Drag -> drag(state, event.point, event.delta, context)
    is GestureSignal.DragEnd -> release(state, event.velocity, context)
    is GestureSignal.Multi -> pinch(state, event.pointers, context)
    is GestureSignal.Reanchor -> result(
        state.copy(
            phase = ViewerPhase.Suppressed, navigationAllowed = false,
            suppressTap = true, pinchPointers = emptyList(), pinchPointerIds = emptySet(),
        ),
    )
    is GestureSignal.AllUp -> result(resetGesture(state))
    is GestureSignal.Cancelled -> cancel(state)
    is GestureSignal.SingleTap -> result(
        state, if (!state.suppressTap) listOf(ViewerAction.ToggleControls) else emptyList(),
    )
    is GestureSignal.DoubleTap -> result(
        state,
        if (!state.suppressTap && context.ready) listOf(ViewerAction.DoubleTap(event.point.asGesturePoint()))
        else emptyList(),
    )
    else -> result(state)
}

private fun startDrag(
    state: ViewerGestureState,
    event: GestureSignal.DragStart,
    context: ViewerGestureContext,
): ViewerGestureResult {
    val phase = when {
        event.axis == Axis.Horizontal -> ViewerPhase.Horizontal
        context.ready && state.transform.zoom.scale > ImageViewerZoom.MinScale -> ViewerPhase.VerticalPan
        state.navigationAllowed -> ViewerPhase.PullDismiss
        else -> ViewerPhase.Suppressed
    }
    val started = state.copy(phase = phase, pullOriginY = event.origin.y)
    return drag(started, event.point, event.initialDelta, context)
}

private fun drag(
    state: ViewerGestureState,
    point: PointPx,
    delta: PointPx,
    context: ViewerGestureContext,
): ViewerGestureResult {
    val transform = state.transform
    val zoom = transform.zoom
    val bounds = context.geometry.bounds(zoom.scale)
    val updated = when (state.phase) {
        ViewerPhase.Horizontal -> {
            val bound = if (context.ready) bounds.maxX else 0f
            val contentX = if (context.ready) zoom.offsetX else 0f
            val split = distributeHorizontal(contentX, transform.rawPageX, delta.x, bound)
            val page = if (state.navigationAllowed) split.rawPageX else 0f
            transform.copy(zoom = zoom.copy(offsetX = split.contentX), rawPageX = page)
        }
        ViewerPhase.VerticalPan -> transform.copy(zoom = context.geometry.clamp(
            zoom.copy(offsetX = zoom.offsetX + delta.x, offsetY = zoom.offsetY + delta.y),
        ))
        ViewerPhase.PullDismiss -> transform.copy(pullY = max(0f, point.y - state.pullOriginY))
        else -> transform
    }
    return result(state.copy(transform = updated))
}

private fun pinch(
    state: ViewerGestureState,
    pointers: List<PointerSample>,
    context: ViewerGestureContext,
): ViewerGestureResult {
    val pair = pointers.sortedBy { it.id }.take(PINCH_POINTER_COUNT)
    val idSet = pointers.map { it.id }.toSet()
    val previous = state.pinchPointers
    val samePointerSet = pair.size == PINCH_POINTER_COUNT &&
        previous.size == PINCH_POINTER_COUNT &&
        idSet == state.pinchPointerIds &&
        pair.map { it.id } == previous.map { it.id }
    val transform = state.transform
    val zoom = if (context.ready && samePointerSet) {
        context.geometry.pinch(
            transform.zoom, previous[0].point.asGesturePoint(), previous[1].point.asGesturePoint(),
            pair[0].point.asGesturePoint(), pair[1].point.asGesturePoint(),
        )
    } else transform.zoom
    val interrupted = transform.rawPageX != 0f || transform.pullY != 0f
    return result(
        state.copy(
            phase = ViewerPhase.Pinching, transform = transform.copy(zoom = zoom, rawPageX = 0f, pullY = 0f),
            navigationAllowed = false, suppressTap = true, pinchPointers = pair, pinchPointerIds = idSet,
        ),
        if (interrupted) listOf(ViewerAction.Return) else emptyList(),
    )
}

private fun release(
    state: ViewerGestureState,
    velocity: VelocityPx,
    context: ViewerGestureContext,
): ViewerGestureResult {
    val transform = state.transform
    val actions = when (state.phase) {
        ViewerPhase.Horizontal -> horizontalRelease(state, velocity, context)
        ViewerPhase.VerticalPan -> glide(state, velocity, context)
        ViewerPhase.PullDismiss -> when {
            transform.pullY >= context.dismissDistancePx && state.navigationAllowed -> listOf(ViewerAction.Dismiss)
            transform.pullY > 0f -> listOf(ViewerAction.Return)
            else -> emptyList()
        }
        else -> emptyList()
    }
    val cleared = if (ViewerAction.Return in actions) transform.copy(rawPageX = 0f, pullY = 0f) else transform
    return result(state.copy(phase = ViewerPhase.Idle, transform = cleared), actions)
}

private fun horizontalRelease(
    state: ViewerGestureState,
    velocity: VelocityPx,
    context: ViewerGestureContext,
): List<ViewerAction> {
    val page = state.transform.rawPageX
    return when {
        page == 0f -> glide(state, velocity, context)
        !state.navigationAllowed -> listOf(ViewerAction.Return)
        else -> when (
            val decision = resolvePageRelease(page, context.pageVelocity, context.availability, context.thresholds)
        ) {
            is PageReleaseDecision.Turn -> listOf(ViewerAction.Turn(decision.direction))
            is PageReleaseDecision.Boundary -> listOf(ViewerAction.Boundary(decision.direction), ViewerAction.Return)
            PageReleaseDecision.Return -> listOf(ViewerAction.Return)
            PageReleaseDecision.None -> emptyList()
        }
    }
}

private fun glide(state: ViewerGestureState, velocity: VelocityPx, context: ViewerGestureContext): List<ViewerAction> {
    val bounds = context.geometry.bounds(state.transform.zoom.scale)
    return if (context.ready && (bounds.maxX > 0f || bounds.maxY > 0f)) {
        listOf(ViewerAction.Glide(velocity))
    } else emptyList()
}

private fun cancel(state: ViewerGestureState): ViewerGestureResult {
    val interrupted = state.transform.rawPageX != 0f || state.transform.pullY != 0f
    val cleared = state.copy(transform = state.transform.copy(rawPageX = 0f, pullY = 0f))
    return result(resetGesture(cleared), if (interrupted) listOf(ViewerAction.Return) else emptyList())
}

private fun resetGesture(state: ViewerGestureState): ViewerGestureState {
    val zoom = state.transform.zoom
    val settled = if (zoom.scale <= REST_SCALE_TOLERANCE) ZoomPanState() else zoom
    return state.copy(
        phase = ViewerPhase.Idle, transform = state.transform.copy(zoom = settled),
        navigationAllowed = true, suppressTap = false, pinchPointers = emptyList(), pinchPointerIds = emptySet(),
    )
}

private fun result(state: ViewerGestureState, actions: List<ViewerAction> = emptyList()) =
    ViewerGestureResult(state, actions)

private fun PointPx.asGesturePoint() = GesturePoint(x, y)

package cn.vectory.syncplayer.imageviewer

import kotlin.math.abs
import kotlin.math.max

/** Direction a single-finger gesture is locked to once it leaves the touch-slop radius. */
internal enum class GestureLock { None, Pan, Pinch, Paging, Dismiss }

/** Side effect requested when a gesture ends or its drag feedback is interrupted. */
internal sealed interface ViewerGestureAction {
    data object Previous : ViewerGestureAction
    data object Next : ViewerGestureAction
    data object Dismiss : ViewerGestureAction

    /** Drag feedback was dropped mid-gesture (a pinch took over): animate it back to rest. */
    data object Settle : ViewerGestureAction
}

/**
 * One frame of gesture output.
 *
 * @param dragging true while [edgeDragX] and [pullY] follow the finger and must be applied as-is;
 * when false they are inert and any value left from an earlier frame settles on its own.
 * @param settle true on the frame that dropped active drag feedback.
 */
internal data class GestureFrame(
    val zoom: ZoomPanState,
    val edgeDragX: Float = 0f,
    val pullY: Float = 0f,
    val dragging: Boolean = false,
    val settle: Boolean = false,
)

/**
 * @param isTap true when the whole gesture was one finger that never left the touch-slop radius.
 * @param position last surface position of the (single) pointer, e.g. the double-tap anchor.
 */
internal data class GestureRelease(
    val actions: List<ViewerGestureAction>,
    val isTap: Boolean,
    val position: GesturePoint,
)

internal data class GestureThresholds(
    val touchSlop: Float,
    val pagingDistance: Float,
    val dismissDistance: Float,
)

/** Visual feedback of the transient (non-zoom) gestures, applied on top of the zoom transform. */
internal object ViewerGestureFeedback {
    /** Fraction of the raw edge overscroll shown as translation (rubber band). */
    const val EdgeDragResistance = 0.35f
    const val PullScaleShrink = 0.25f
    const val PullAlphaFade = 0.6f
    const val DismissHeightFraction = 0.2f
}

/** Pull distance that dismisses: a fraction of the viewport height, never below [minimum]. */
internal fun dismissDistance(viewportHeight: Float, minimum: Float): Float =
    max(minimum, viewportHeight * ViewerGestureFeedback.DismissHeightFraction)

internal fun isDoubleTap(first: GesturePoint, second: GesturePoint, maxDistance: Float): Boolean =
    first.distanceTo(second) <= maxDistance

/**
 * One gesture, from the first pointer down to the last pointer up. Single-use: create it per
 * gesture with the zoom state at gesture start and feed it every pointer event.
 *
 * The direction is locked once a pointer travels past the touch slop and never changes afterwards:
 *  - horizontal: pan while content remains in that direction, otherwise page;
 *  - vertical: pan when zoomed, otherwise a downward pull dismisses (an upward drag does nothing);
 *  - a second finger always takes over as a pinch; the finger left after a pinch re-anchors and pans.
 * Overscroll past a content edge while panning feeds the same page-flip accumulator as paging.
 */
internal class ImageViewerGesturePipeline(
    private val geometry: GestureGeometry,
    private val thresholds: GestureThresholds,
    start: ZoomPanState,
) {
    var zoom: ZoomPanState = start
        private set
    var lock: GestureLock = GestureLock.None
        private set

    private var edgeDragX = 0f
    private var pullY = 0f
    private val pressed = LinkedHashMap<Long, GesturePoint>()
    private var origin = GesturePoint.Zero
    private var position = GesturePoint.Zero
    private var tapArmed = true
    private var multiTouch = false

    /** Registers the first pointer of the gesture. */
    fun start(id: Long, point: GesturePoint) {
        origin = point
        position = point
        pressed[id] = point
    }

    /** Feeds the currently pressed pointers of one pointer event. */
    fun move(samples: List<GestureSample>): GestureFrame = when {
        samples.size >= 2 -> pinchTo(samples)
        samples.size == 1 -> drag(samples.first())
        else -> frame()
    }

    /** Ends the gesture; call when the last pointer goes up. */
    fun release(): GestureRelease {
        val flip = when {
            edgeDragX > thresholds.pagingDistance -> ViewerGestureAction.Previous
            edgeDragX < -thresholds.pagingDistance -> ViewerGestureAction.Next
            else -> null
        }
        // A real page flip changes the image, which starts at rest; at the first/last image the
        // request stays and the refused overscroll has to spring back — settle in both cases.
        val dismissed = flip == null && pullY >= thresholds.dismissDistance
        val actions = buildList {
            if (flip != null) add(flip)
            if (dismissed) add(ViewerGestureAction.Dismiss)
            if (edgeDragX != 0f || (pullY != 0f && !dismissed)) add(ViewerGestureAction.Settle)
        }
        val isTap = tapArmed && pressed.size == 1 && lock == GestureLock.None && !multiTouch
        return GestureRelease(actions, isTap, position)
    }

    private fun drag(sample: GestureSample): GestureFrame {
        val previous = pressed[sample.id]
        pressed[sample.id] = sample.point
        position = sample.point
        if (previous == null || lock == GestureLock.Pinch) {
            // A pointer that was never tracked, or the finger left after a pinch: pan from here on
            // without a jump, and never count the remainder of the gesture as a tap.
            tapArmed = false
            lock = if (zoom.scale > ImageViewerZoom.MinScale) GestureLock.Pan else GestureLock.None
            return frame()
        }
        if (lock == GestureLock.None) lock = resolveLock(sample.point)
        val wasOverscrolled = edgeDragX != 0f
        val delta = sample.point - previous
        when (lock) {
            GestureLock.Pan -> pan(delta)
            GestureLock.Paging -> edgeDragX += delta.x
            GestureLock.Dismiss -> pullY = max(0f, pullY + delta.y)
            GestureLock.None, GestureLock.Pinch -> Unit
        }
        return frame(wasOverscrolled)
    }

    private fun resolveLock(point: GesturePoint): GestureLock {
        val delta = point - origin
        if (max(abs(delta.x), abs(delta.y)) <= thresholds.touchSlop) return GestureLock.None
        val horizontal = abs(delta.x) > abs(delta.y)
        return when {
            !horizontal && zoom.scale > ImageViewerZoom.MinScale -> GestureLock.Pan
            !horizontal -> GestureLock.Dismiss
            geometry.canPanHorizontally(zoom, delta.x) -> GestureLock.Pan
            else -> GestureLock.Paging
        }
    }

    /** Pans by [delta]; motion that would leave the content bounds accumulates as page overscroll. */
    private fun pan(delta: GesturePoint) {
        val bounds = geometry.bounds(zoom.scale)
        val desiredX = zoom.offsetX + edgeDragX + delta.x
        val clampedX = desiredX.coerceIn(-bounds.maxX, bounds.maxX)
        edgeDragX = desiredX - clampedX
        zoom = zoom.copy(
            offsetX = clampedX,
            offsetY = (zoom.offsetY + delta.y).coerceIn(-bounds.maxY, bounds.maxY),
        )
    }

    private fun pinchTo(samples: List<GestureSample>): GestureFrame {
        val interrupted = edgeDragX != 0f || pullY != 0f
        val pair = samples.sortedBy { it.id }.take(2)
        val (a, b) = pair
        val previousA = pressed[a.id]
        val previousB = pressed[b.id]
        if (lock == GestureLock.Pinch && previousA != null && previousB != null) {
            zoom = geometry.pinch(zoom, previousA, previousB, a.point, b.point)
        }
        pressed.clear()
        samples.forEach { pressed[it.id] = it.point }
        lock = GestureLock.Pinch
        tapArmed = false
        multiTouch = true
        if (interrupted) {
            edgeDragX = 0f
            pullY = 0f
        }
        return frame().copy(settle = interrupted)
    }

    private fun frame(wasOverscrolled: Boolean = false) = GestureFrame(
        zoom = zoom,
        edgeDragX = edgeDragX,
        pullY = pullY,
        dragging = wasOverscrolled || edgeDragX != 0f || lock == GestureLock.Paging || lock == GestureLock.Dismiss,
    )
}

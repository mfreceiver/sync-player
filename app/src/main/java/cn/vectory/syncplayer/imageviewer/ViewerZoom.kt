package cn.vectory.syncplayer.imageviewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Animatable-backed zoom and transient drag feedback, all in viewport pixels. Gesture frames snap
 * ([apply]) while settles and zoom transitions animate with the shared MotionTokens specs.
 * Created per image request so paging always starts from rest.
 */
@Stable
internal class ViewerZoom(
    private val scope: CoroutineScope,
    private val decay: DecayAnimationSpec<Float>,
    private val zoomSpec: AnimationSpec<Float>,
    private val settleSpec: AnimationSpec<Float>,
) {
    val scale = Animatable(ImageViewerZoom.MinScale)
    val offsetX = Animatable(0f)
    val offsetY = Animatable(0f)

    /** Raw page-flip overscroll in pixels; rendered through [ViewerGestureFeedback.EdgeDragResistance]. */
    val edgeDrag = Animatable(0f)

    /** Downward pull-to-dismiss distance in pixels. */
    val pull = Animatable(0f)

    /** Pull distance that dismisses; refreshed whenever a gesture starts. */
    val dismissDistance = mutableFloatStateOf(1f)

    /** Snapshot states, for reads from semantics and graphicsLayer blocks. */
    val scaleState = scale.asState()
    val offsetXState = offsetX.asState()
    val offsetYState = offsetY.asState()
    val edgeDragState = edgeDrag.asState()
    val pullState = pull.asState()

    fun current() = ZoomPanState(scale.value, offsetX.value, offsetY.value)

    private var glide: Job? = null
    private var motionGen: Long = 0L

    /** Stop at the visible position synchronously before the next gesture takes its snapshot. */
    suspend fun takeOver(): Boolean {
        val moving = glide?.isActive == true
        motionGen++
        glide?.cancel()
        glide = null
        scale.stop()
        offsetX.stop()
        offsetY.stop()
        edgeDrag.stop()
        pull.stop()
        return moving
    }

    fun fling(velocity: GesturePoint, bounds: PanBounds) {
        if (velocity == GesturePoint.Zero) return
        val token = ++motionGen
        glide?.cancel()
        glide = scope.launch {
            launch { offsetX.glideWithin(velocity.x, bounds.maxX) { motionGen == token } }
            offsetY.glideWithin(velocity.y, bounds.maxY) { motionGen == token }
        }
    }

    private suspend fun Animatable<Float, AnimationVector1D>.glideWithin(
        speed: Float,
        limit: Float,
        isCurrent: () -> Boolean,
    ) {
        if (speed == 0f || limit <= 0f || !isCurrent()) return
        updateBounds(-limit, limit)
        try {
            animateDecay(speed, decay) {
                if (!isCurrent()) throw CancellationException()
            }
        } finally {
            updateBounds(null, null)
        }
    }

    /** Applies one gesture frame: zoom always, drag feedback only while it follows the finger. */
    suspend fun apply(frame: GestureFrame) {
        if (frame.settle) settle()
        if (frame.zoom != current()) {
            scale.snapTo(frame.zoom.scale)
            offsetX.snapTo(frame.zoom.offsetX)
            offsetY.snapTo(frame.zoom.offsetY)
        }
        if (frame.dragging) {
            edgeDrag.snapTo(frame.edgeDragX)
            pull.snapTo(frame.pullY)
        }
    }

    /** Animates scale and pan together to [target] (double tap, accessibility zoom). */
    suspend fun zoomTo(target: ZoomPanState) {
        glide?.cancelAndJoin()
        coroutineScope {
            launch { scale.animateTo(target.scale, zoomSpec) }
            launch { offsetX.animateTo(target.offsetX, zoomSpec) }
            offsetY.animateTo(target.offsetY, zoomSpec)
        }
    }

    /** Animates the transient drag feedback back to rest (cancelled page flip or pull). */
    suspend fun settleFeedback() {
        coroutineScope {
            launch { edgeDrag.animateTo(0f, settleSpec) }
            pull.animateTo(0f, settleSpec)
        }
    }

    /** Fire-and-forget [settleFeedback] for callers that are not in a suspend context. */
    fun settle() {
        scope.launch { settleFeedback() }
    }
}

package cn.vectory.syncplayer.imageviewer

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import cn.vectory.syncplayer.ui.theme.MotionTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal data class MotionSnapshot(
    val transform: ViewerTransform,
    val wasGliding: Boolean,
    val interruptedTurn: PageTransition?,
)

internal interface ViewerMotionController {
    fun snapshot(): ViewerTransform
    fun takeOver(): MotionSnapshot
    fun apply(frame: ViewerTransform)
    fun returnToCenter()
    fun turn(transition: PageTransition)
    fun glide(velocity: VelocityPx, bounds: PanBounds)
    fun zoomTo(target: ZoomPanState)
    fun cancel(reason: CancelReason)
}

/** All methods are called on the UI thread. A generation owns every frame and completion. */
internal class MotionTokenGuard {
    private var generation = 0L
    private var gliding = false
    private var transition: PageTransition? = null

    fun begin(glide: Boolean = false, turn: PageTransition? = null): Long {
        generation++
        gliding = glide
        transition = turn
        return generation
    }

    fun takeOver(transform: ViewerTransform): MotionSnapshot {
        val result = MotionSnapshot(transform, gliding, transition)
        begin()
        return result
    }

    fun owns(token: Long): Boolean = generation == token

    fun finish(token: Long): Boolean {
        val valid = owns(token)
        if (valid) {
            gliding = false
            transition = null
        }
        return valid
    }
}

internal fun turnTarget(direction: PageDirection, width: Float): Float = when (direction) {
    PageDirection.Previous -> width
    PageDirection.Next -> -width
}

internal fun turnDuration(duration: Int): Int = duration.coerceIn(MotionTokens.FastMs, MotionTokens.EmphasisMs)

internal class DefaultViewerMotionController(
    private val scope: CoroutineScope,
    private val decay: DecayAnimationSpec<Float>,
    private val viewport: () -> GestureSize,
    private val onTurnFinished: (PageTransition) -> Unit,
) : ViewerMotionController {
    private val guard = MotionTokenGuard()
    private var frame by mutableStateOf(ViewerTransform())
    private var job: Job? = null

    override fun snapshot(): ViewerTransform = frame

    private fun stop() {
        job?.cancel()
        job = null
    }

    override fun takeOver(): MotionSnapshot {
        val result = guard.takeOver(frame)
        stop()
        return result
    }

    override fun apply(frame: ViewerTransform) {
        guard.begin()
        stop()
        this.frame = frame
    }

    override fun cancel(reason: CancelReason) {
        guard.begin()
        stop()
        frame = frame.copy(rawPageX = 0f, pullY = 0f)
    }

    private fun start(glide: Boolean = false, turn: PageTransition? = null, block: suspend (Long) -> Unit) {
        val token = guard.begin(glide, turn)
        stop()
        job = scope.launch { block(token) }
    }

    private suspend fun animate(
        from: Float,
        to: Float,
        duration: Int,
        token: Long,
        update: (Float) -> Unit,
    ) {
        AnimationState(initialValue = from).animateTo(
            to,
            tween(duration, easing = MotionTokens.StandardEasing),
        ) {
            if (guard.owns(token)) update(value) else cancelAnimation()
        }
    }

    override fun returnToCenter() = start { token ->
        coroutineScope {
            launch { animate(frame.rawPageX, 0f, MotionTokens.StandardMs, token) { frame = frame.copy(rawPageX = it) } }
            launch { animate(frame.pullY, 0f, MotionTokens.StandardMs, token) { frame = frame.copy(pullY = it) } }
        }
        guard.finish(token)
    }

    override fun turn(transition: PageTransition) = start(turn = transition) { token ->
        val target = turnTarget(transition.direction, viewport().width)
        animate(frame.rawPageX, target, turnDuration(MotionTokens.StandardMs), token) {
            frame = frame.copy(rawPageX = it)
        }
        if (guard.finish(token)) onTurnFinished(transition)
    }

    override fun zoomTo(target: ZoomPanState) = start { token ->
        coroutineScope {
            launch { animate(frame.zoom.scale, target.scale, MotionTokens.EmphasisMs, token) {
                frame = frame.copy(zoom = frame.zoom.copy(scale = it))
            } }
            launch { animate(frame.zoom.offsetX, target.offsetX, MotionTokens.EmphasisMs, token) {
                frame = frame.copy(zoom = frame.zoom.copy(offsetX = it))
            } }
            launch { animate(frame.zoom.offsetY, target.offsetY, MotionTokens.EmphasisMs, token) {
                frame = frame.copy(zoom = frame.zoom.copy(offsetY = it))
            } }
        }
        guard.finish(token)
    }

    private suspend fun glideAxis(start: Float, speed: Float, limit: Float, token: Long, update: (Float) -> Unit) {
        val safeLimit = limit.coerceAtLeast(0f)
        AnimationState(initialValue = start.coerceIn(-safeLimit, safeLimit), initialVelocity = speed).animateDecay(decay) {
            if (guard.owns(token)) {
                val bounded = value.coerceIn(-safeLimit, safeLimit)
                update(bounded)
                if (bounded != value || safeLimit == 0f) cancelAnimation()
            } else {
                cancelAnimation()
            }
        }
    }

    override fun glide(velocity: VelocityPx, bounds: PanBounds) = start(glide = true) { token ->
        coroutineScope {
            launch { glideAxis(frame.zoom.offsetX, velocity.x, bounds.maxX, token) {
                frame = frame.copy(zoom = frame.zoom.copy(offsetX = it))
            } }
            launch { glideAxis(frame.zoom.offsetY, velocity.y, bounds.maxY, token) {
                frame = frame.copy(zoom = frame.zoom.copy(offsetY = it))
            } }
        }
        guard.finish(token)
    }
}

@Composable
internal fun rememberViewerMotionController(
    viewport: GestureSize,
    onTurnFinished: (PageTransition) -> Unit,
): ViewerMotionController {
    val scope = rememberCoroutineScope()
    val decay = rememberSplineBasedDecay<Float>()
    val currentViewport = rememberUpdatedState(viewport)
    val currentCallback = rememberUpdatedState(onTurnFinished)
    val controller = remember(scope, decay) {
        DefaultViewerMotionController(scope, decay, { currentViewport.value }, { currentCallback.value(it) })
    }
    DisposableEffect(controller) {
        onDispose { controller.cancel(CancelReason.Detached) }
    }
    return controller
}

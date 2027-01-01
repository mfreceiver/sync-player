package cn.vectory.syncplayer.imageviewer

import android.os.SystemClock
import android.view.ViewConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntSize
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.Edge
import cn.vectory.syncplayer.ui.gesture.GestureDeadline
import cn.vectory.syncplayer.ui.gesture.GestureInput
import cn.vectory.syncplayer.ui.gesture.GestureKernel
import cn.vectory.syncplayer.ui.gesture.GestureOutput
import cn.vectory.syncplayer.ui.gesture.GesturePolicy
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import cn.vectory.syncplayer.ui.gesture.PointerSample
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import cn.vectory.syncplayer.ui.gesture.classifyEdge
import cn.vectory.syncplayer.ui.gesture.filterVelocity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

private const val DOUBLE_TAP_DISTANCE_DP = 100f
private const val DISMISS_MINIMUM_DP = 96f
private const val PAGE_VELOCITY_STALE_MS = 80L

internal fun Modifier.viewerPointerInput(
    window: ViewerWindow,
    geometry: GestureGeometry,
    ready: Boolean,
    motion: ViewerMotionController,
    onAction: (ViewerAction) -> Unit,
): Modifier = this then ViewerPointerElement(window, geometry, ready, motion, onAction)

private data class ViewerPointerElement(
    val window: ViewerWindow,
    val geometry: GestureGeometry,
    val ready: Boolean,
    val motion: ViewerMotionController,
    val onAction: (ViewerAction) -> Unit,
) : ModifierNodeElement<ViewerPointerNode>() {
    override fun create() = ViewerPointerNode(window, geometry, ready, motion, onAction)
    override fun update(node: ViewerPointerNode) = node.update(window, geometry, ready, motion, onAction)
    override fun InspectorInfo.inspectableProperties() { name = "viewerPointerInput" }
}

internal data class PointerSettings(
    val policy: GesturePolicy,
    val density: Float,
    val minimumVelocity: Float,
    val maximumVelocity: Float,
    val leftInset: Float,
    val rightInset: Float,
)

/** One adapter session. The two trackers are deliberately fed different coordinate histories. */
@Suppress("TooManyFunctions")
internal class ViewerPointerSession(
    private var window: ViewerWindow,
    private var geometry: GestureGeometry,
    private var ready: Boolean,
    private var motion: ViewerMotionController,
    private var onAction: (ViewerAction) -> Unit,
    private val settings: PointerSettings,
) {
    private val kernel = GestureKernel(settings.policy)
    private var state = ViewerGestureState(transform = motion.snapshot())
    private val panVelocityTracker = VelocityTracker()
    private val pageVelocityTracker = VelocityTracker()
    private var pointerIds = emptySet<Long>()
    private var edge = Edge.None
    private var origin = PointPx(0f, 0f)
    private var yielding = false
    private var suppressTapForGesture = false
    private var interruptedTurn: PageTransition? = null
    private var interruptedReturn = false
    private var gestureMoved = false
    private var lastPageSampleTime: Long? = null
    private var deferActions = false
    private val deferredActions = mutableListOf<ViewerAction>()
    var deadline: GestureDeadline? = null
        private set
    var pageVelocity = VelocityPx(0f, 0f)
        private set

    fun update(window: ViewerWindow, geometry: GestureGeometry, ready: Boolean, motion: ViewerMotionController,
        onAction: (ViewerAction) -> Unit) {
        val mediaChanged = this.window.current.key != window.current.key
        val geometryChanged = this.geometry.viewport != geometry.viewport || this.geometry.content != geometry.content
        if (mediaChanged || geometryChanged || this.motion !== motion) {
            val reason = if (mediaChanged) CancelReason.MediaChanged else CancelReason.GeometryChanged
            kernel.reset(reason)
            deadline = null
            pointerIds = emptySet()
            clearVelocity()
            if (mediaChanged) {
                state = ViewerGestureState(transform = ViewerTransform())
            } else {
                val current = motion.snapshot()
                motion.cancel(reason)
                // Keep only clamped zoom; geometry change cancels any in-flight page/pull offset.
                state = ViewerGestureState(transform = ViewerTransform(zoom = geometry.clamp(current.zoom)))
                motion.apply(state.transform)
            }
        }
        this.window = window
        this.geometry = geometry
        this.ready = ready
        this.motion = motion
        this.onAction = onAction
    }

    fun down(sample: PointerSample, time: Long): Boolean {
        clearVelocity()
        val snapshot = motion.takeOver()
        interruptedTurn = snapshot.interruptedTurn
        val hasResidualOffset = snapshot.transform.rawPageX != 0f || snapshot.transform.pullY != 0f
        interruptedReturn = hasResidualOffset && interruptedTurn == null
        suppressTapForGesture = snapshot.wasGliding || interruptedTurn != null || interruptedReturn
        gestureMoved = false
        deferredActions.clear()
        if (suppressTapForGesture) kernel.reset(CancelReason.Superseded)
        state = ViewerGestureState(transform = snapshot.transform, suppressTap = suppressTapForGesture)
        pointerIds = setOf(sample.id)
        origin = sample.point
        edge = classifyStart(sample.point.x)
        yielding = false
        panVelocityTracker.addPosition(time, state.transform.zoom.offset())
        process(kernel.accept(GestureInput.Down(sample, time)))
        return edge == Edge.None
    }

    private fun classifyStart(x: Float): Edge {
        val result = classifyEdge(x, geometry.viewport.width, settings.leftInset, settings.rightInset)
        return when (result) {
            Edge.Left -> if (settings.leftInset > 0f) result else Edge.None
            Edge.Right -> if (settings.rightInset > 0f) result else Edge.None
            Edge.None -> result
        }
    }

    fun move(samples: List<PointerSample>, time: Long): Boolean {
        if (yielding || samples.isEmpty()) return false
        return moveActive(samples, time)
    }

    private fun moveActive(samples: List<PointerSample>, time: Long): Boolean {
        val ids = samples.map { it.id }.toSet()
        if (ids != pointerIds) {
            pointerIds = ids
            clearVelocity()
            process(kernel.accept(GestureInput.PointerSetChanged(samples, time)))
            return edge == Edge.None
        }
        return moveUnchangedPointers(samples, time)
    }

    private fun moveUnchangedPointers(samples: List<PointerSample>, time: Long): Boolean {
        val point = samples.singleOrNull()?.point
        if (point != null && hypot(point.x - origin.x, point.y - origin.y) > settings.policy.touchSlopPx) {
            gestureMoved = true
        }
        if (point != null && shouldYield(point)) {
            cancel(CancelReason.Consumed)
            yielding = true
        }
        if (yielding || edge != Edge.None) return false
        val previousPage = state.transform.rawPageX
        process(kernel.accept(GestureInput.Move(samples, time)))
        if (point != null) panVelocityTracker.addPosition(time, state.transform.zoom.offset())
        val page = state.transform.rawPageX
        if (page == 0f || previousPage == 0f) {
            pageVelocityTracker.resetTracking()
            lastPageSampleTime = null
        }
        if (point != null && page != 0f && page != previousPage) {
            pageVelocityTracker.addPosition(time, Offset(page, point.y))
            lastPageSampleTime = time
        }
        return edge == Edge.None
    }

    private fun shouldYield(point: PointPx): Boolean {
        if (edge == Edge.None) return false
        val dx = point.x - origin.x
        val dy = point.y - origin.y
        if (abs(dy) > settings.policy.touchSlopPx && abs(dy) > abs(dx) * settings.policy.axisRatio) edge = Edge.None
        val fromLeft = edge == Edge.Left && dx > 0f
        val fromRight = edge == Edge.Right && dx < 0f
        val inward = fromLeft || fromRight
        val horizontal = abs(dx) > settings.policy.touchSlopPx && abs(dx) > abs(dy) * settings.policy.axisRatio
        if (horizontal && !inward) edge = Edge.None
        return horizontal && inward
    }

    fun up(sample: PointerSample, time: Long): Boolean {
        if (yielding) return false
        return finishUp(sample, time)
    }

    private fun finishUp(sample: PointerSample, time: Long): Boolean {
        if (pointerIds.size > 1) {
            process(kernel.accept(GestureInput.PointerSetChanged(emptyList(), time)))
            pointerIds = emptySet()
            clearVelocity()
            return true
        }
        return releaseSingle(sample, time)
    }

    private fun releaseSingle(sample: PointerSample, time: Long): Boolean {
        val consume = move(listOf(sample), time)
        if (yielding) return false
        val pan = velocity(panVelocityTracker)
        pageVelocity = if (lastPageSampleTime?.let { time - it <= PAGE_VELOCITY_STALE_MS } == true) {
            velocity(pageVelocityTracker)
        } else VelocityPx(0f, 0f)
        deferActions = !consume
        try {
            process(kernel.accept(GestureInput.Up(sample, time, pan)))
        } finally {
            deferActions = false
        }
        if (suppressTapForGesture && !gestureMoved) {
            kernel.reset(CancelReason.Superseded)
            deadline = null
            val turn = interruptedTurn
            if (turn != null) motion.turn(turn) else if (interruptedReturn) motion.returnToCenter()
        }
        interruptedTurn = null
        interruptedReturn = false
        pointerIds = emptySet()
        return consume
    }

    fun flushDeferredActions() {
        val pending = deferredActions.toList()
        deferredActions.clear()
        pending.forEach(onAction)
    }

    fun discardDeferredActions() {
        deferredActions.clear()
    }

    fun timeout(token: Long, time: Long) {
        if (deadline?.token == token) process(kernel.accept(GestureInput.Timeout(token, time)))
    }

    fun cancel(reason: CancelReason) {
        val output = kernel.reset(reason)
        output.signals.forEach { signal ->
            state = reduceViewerGesture(state, signal, context()).state
        }
        deadline = null
        pointerIds = emptySet()
        interruptedTurn = null
        interruptedReturn = false
        deferredActions.clear()
        clearVelocity()
        motion.cancel(reason)
        motion.apply(state.transform)
    }

    private fun process(output: GestureOutput) {
        val actions = mutableListOf<ViewerAction>()
        val previousTransform = state.transform
        output.signals.forEach { signal ->
            if (signal is GestureSignal.DragStart || signal is GestureSignal.Multi) gestureMoved = true
            if (suppressTapForGesture && (signal is GestureSignal.SingleTap || signal is GestureSignal.DoubleTap)) {
                return@forEach
            }
            val result = reduceViewerGesture(state, signal, context())
            state = result.state
            actions.addAll(result.actions)
        }
        if (state.transform != previousTransform) motion.apply(state.transform)
        deadline = output.deadlines.singleOrNull()
        if (deferActions) deferredActions.addAll(actions) else actions.forEach(onAction)
    }

    private fun context() = ViewerGestureContext(
        geometry, ready, window.availability(),
        pageThresholds(
            geometry.viewport.width, settings.density, settings.policy.touchSlopPx, settings.minimumVelocity,
        ),
        dismissDistance(geometry.viewport.height, DISMISS_MINIMUM_DP * settings.density), pageVelocity,
    )

    private fun velocity(tracker: VelocityTracker): VelocityPx {
        val v = tracker.calculateVelocity()
        return filterVelocity(VelocityPx(v.x, v.y), settings.minimumVelocity, settings.maximumVelocity)
    }

    private fun clearVelocity() {
        panVelocityTracker.resetTracking()
        pageVelocityTracker.resetTracking()
        lastPageSampleTime = null
        pageVelocity = VelocityPx(0f, 0f)
    }
}

private fun ZoomPanState.offset() = Offset(offsetX, offsetY)

private class ViewerPointerNode(
    private var window: ViewerWindow,
    private var geometry: GestureGeometry,
    private var ready: Boolean,
    private var motion: ViewerMotionController,
    private var onAction: (ViewerAction) -> Unit,
) : Modifier.Node(), PointerInputModifierNode, CompositionLocalConsumerModifierNode {
    private var session: ViewerPointerSession? = null
    private var timer: Job? = null
    private var timerToken: Long? = null
    private var active = false
    private var relinquished = false
    private var checkFinalConsumption = false

    fun update(window: ViewerWindow, geometry: GestureGeometry, ready: Boolean, motion: ViewerMotionController,
        onAction: (ViewerAction) -> Unit) {
        val geometryChanged = this.geometry.viewport != geometry.viewport || this.geometry.content != geometry.content
        val changed = this.window.current.key != window.current.key || geometryChanged || this.motion !== motion
        session?.update(window, geometry, ready, motion, onAction)
        this.window = window
        this.geometry = geometry
        this.ready = ready
        this.motion = motion
        this.onAction = onAction
        if (changed) {
            relinquished = relinquished || active
            active = false
            schedule()
        }
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        when (pass) {
            PointerEventPass.Main -> handleEvent(pointerEvent)
            PointerEventPass.Final -> {
                if (checkFinalConsumption) {
                    if (pointerEvent.changes.any { it.isConsumed }) {
                        session?.discardDeferredActions()
                        cancel(CancelReason.Consumed)
                    } else {
                        session?.flushDeferredActions()
                    }
                }
                checkFinalConsumption = false
            }
            else -> Unit
        }
    }

    private fun handleEvent(pointerEvent: PointerEvent) {
        val changes = pointerEvent.changes
        checkFinalConsumption = false
        if (changes.any { it.isConsumed }) {
            cancel(CancelReason.Consumed)
            relinquished = changes.any { it.pressed }
            return
        }
        val pressed = changes.filter { it.pressed }
        if (relinquished) {
            if (pressed.isEmpty()) relinquished = false
            return
        }
        if (dispatchChanges(changes, pressed)) {
            changes.forEach { it.consume() }
        } else {
            checkFinalConsumption = true
        }
        schedule()
    }

    private fun dispatchChanges(
        changes: List<androidx.compose.ui.input.pointer.PointerInputChange>,
        pressed: List<androidx.compose.ui.input.pointer.PointerInputChange>,
    ): Boolean {
        val current = session ?: createSession().also { session = it }
        val down = changes.firstOrNull { it.pressed && !it.previousPressed }
        return when {
            !active && down != null -> {
                active = true
                current.down(down.sample(), down.uptimeMillis)
            }
            !active -> false
            pressed.isEmpty() -> {
                active = false
                val last = changes.firstOrNull()
                last != null && current.up(last.sample(), last.uptimeMillis)
            }
            else -> current.move(pressed.map { it.sample() }, changes.first().uptimeMillis)
        }
    }

    private fun createSession(): ViewerPointerSession {
        val view = currentValueOf(LocalView)
        val platform = ViewConfiguration.get(view.context)
        val config = currentValueOf(LocalViewConfiguration)
        val density = currentValueOf(LocalDensity).density
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemGestures())
        val policy = GesturePolicy(
            config.touchSlop, DOUBLE_TAP_DISTANCE_DP * density, config.doubleTapMinTimeMillis,
            config.doubleTapTimeoutMillis, null,
        )
        val settings = PointerSettings(
            policy, density, platform.scaledMinimumFlingVelocity.toFloat(),
            platform.scaledMaximumFlingVelocity.toFloat(),
            insets?.left?.toFloat() ?: 0f, insets?.right?.toFloat() ?: 0f,
        )
        return ViewerPointerSession(window, geometry, ready, motion, onAction, settings)
    }

    private fun schedule() {
        val deadline = session?.deadline
        if (timerToken == deadline?.token) return
        timer?.cancel()
        timerToken = deadline?.token
        if (deadline != null) timer = coroutineScope.launch {
            delay((deadline.atMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            session?.timeout(deadline.token, SystemClock.uptimeMillis())
            timerToken = null
            schedule()
        }
    }

    private fun cancel(reason: CancelReason) {
        session?.cancel(reason)
        relinquished = active && reason == CancelReason.Consumed
        active = false
        schedule()
    }

    override fun onAttach() { relinquished = false }
    override fun onCancelPointerInput() = cancel(CancelReason.Platform)
    override fun onDetach() {
        cancel(CancelReason.Detached)
        timer?.cancel()
        session = null
    }
}

private fun androidx.compose.ui.input.pointer.PointerInputChange.sample() =
    PointerSample(id.value, PointPx(position.x, position.y))

package cn.vectory.syncplayer.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.media3.ui.PlayerView
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.Edge
import cn.vectory.syncplayer.ui.gesture.GestureInput
import cn.vectory.syncplayer.ui.gesture.GestureKernel
import cn.vectory.syncplayer.ui.gesture.GestureOutput
import cn.vectory.syncplayer.ui.gesture.GesturePolicy
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import cn.vectory.syncplayer.ui.gesture.PointerSample
import cn.vectory.syncplayer.ui.gesture.VelocityPx

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
open class GesturePlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    private companion object {
        const val EDGE_BACK_WIDTH_DP = 24f
        const val EDGE_BACK_THRESHOLD_DP = 48f
        const val DOUBLE_TAP_MIN_MS = 40L
        const val DEFAULT_SPEED_MULTIPLIER = 2.0f
    }

    private val playerView = PlayerView(context).apply {
        controllerAutoShow = false
        useController = false
    }
    private val systemGestureExclusionRects = listOf(Rect(), Rect())

    var gestureListener: GestureListener? = null
    var speedMultiplier: Float = DEFAULT_SPEED_MULTIPLIER
    var videoDuration: Long = 0L
    var currentPosition: Long = 0L
    var positionProvider: (() -> Long)? = null
    var durationProvider: (() -> Long)? = null
    var seekPrecisionProvider: (() -> Float)? = null
    private val configuration = ViewConfiguration.get(context)
    private val kernel = GestureKernel(GesturePolicy(
        touchSlopPx = configuration.scaledTouchSlop.toFloat(),
        doubleTapSlopPx = configuration.scaledDoubleTapSlop.toFloat(),
        doubleTapMinMs = DOUBLE_TAP_MIN_MS,
        doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
        longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong(),
    ))
    private var gestureState = PlayerGestureState()
    private var activePointerId: Int? = null
    private val deadlineHandler = Handler(Looper.getMainLooper())
    private var deadlineCallback: Runnable? = null
    internal var interactionEnabled: Boolean = true
        set(value) {
            if (field && !value) cancelActiveGesture(CancelReason.Consumed)
            field = value
        }
    internal val frozenSeekDurationMs: Long?
        get() = (gestureState.phase as? PlayerGesturePhase.Seeking)?.durationMs
    val isGestureSeeking: Boolean get() = gestureState.phase is PlayerGesturePhase.Seeking

    /**
     * The player UI is unconditionally immersive (system bars always hidden, video
     * fills the container), so edge-return is always enabled while playing.
     */
    var edgeBackEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updateSystemGestureExclusionRects()
        }

    private var singleTapCallback: (() -> Unit)? = null

    interface GestureListener {
        fun onSpeedUpChanged(speedUp: Boolean)

        /**
         * Seek commit at gesture end. [basePositionMs] is the FROZEN position
         * captured when the gesture started; [offsetMs] is clamped relative to
         * that base (AND-014). The receiver must compute the final target as
         * `basePositionMs + offsetMs` — never from the live player position.
         */
        fun onSeekTo(offsetMs: Long, basePositionMs: Long)
        fun onSeekStarted(anchorMs: Long) {}
        fun onSeekCancelled() {}
        fun onVolumeGestureStart()
        fun onVolumeChanged(totalDelta: Float)
        fun onBrightnessChanged(delta: Float)
        /** Fractions preserve the existing zone mapping while locating the Aurora ripple. */
        fun onDoubleTap(zone: DoubleTapZone, xFraction: Float, yFraction: Float)
        fun onSeekOverlay(positionMs: Long, durationMs: Long) {}
        fun onLongPressSpeedOverlay(multiplier: Float) {}
        fun onHideOverlay() {}
        fun onEdgeBack() {}
    }

    enum class DoubleTapZone { PREVIOUS, NEXT, CENTER_TOP, CENTER_BOTTOM }

    fun setOnSingleTapCallback(callback: (() -> Unit)?) {
        singleTapCallback = callback
    }

    init {
        addView(playerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (changed) cancelActiveGesture(CancelReason.GeometryChanged)
        super.onLayout(changed, left, top, right, bottom)
        updateSystemGestureExclusionRects()
    }

    override fun onDetachedFromWindow() {
        cancelActiveGesture(CancelReason.Detached)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelActiveGesture(CancelReason.FocusLost)
    }

    private fun updateSystemGestureExclusionRects() {
        if (!edgeBackEnabled || width == 0 || height == 0) {
            setSystemGestureExclusionRects(emptyList())
            return
        }
        val edgeWidth = minOf(edgeBackWidthPx, width)
        systemGestureExclusionRects[0].set(0, 0, edgeWidth, height)
        systemGestureExclusionRects[1].set(width - edgeWidth, 0, width, height)
        setSystemGestureExclusionRects(systemGestureExclusionRects)
    }

    private val edgeBackWidthPx: Int
        get() = (EDGE_BACK_WIDTH_DP * resources.displayMetrics.density).toInt()

    private val edgeBackThresholdPx: Float
        get() = EDGE_BACK_THRESHOLD_DP * resources.displayMetrics.density

    fun getPlayerView(): PlayerView = playerView

    fun cancelSeekGesture() {
        cancelActiveGesture(CancelReason.Superseded)
    }

    internal fun cancelActiveGesture(reason: CancelReason) {
        activePointerId = null
        process(kernel.accept(GestureInput.Cancel(reason)))
        gestureState = PlayerGestureState()
        deadlineCallback?.let(deadlineHandler::removeCallbacks)
        deadlineCallback = null
    }

    override fun performClick(): Boolean {
        val handled = super.performClick()
        val callback = singleTapCallback ?: return handled
        callback()
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val transition = resolveTouchInput(event, activePointerId, interactionEnabled)
        if (transition.cancelReason != null) {
            cancelActiveGesture(transition.cancelReason)
        }
        if (transition.input != null) {
            activePointerId = transition.nextPointerId
            process(kernel.accept(transition.input), event.actionMasked == MotionEvent.ACTION_MOVE)
        }
        if (gestureState.phase !is PlayerGesturePhase.Idle && gestureState.phase !is PlayerGesturePhase.Pending) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return true
    }

    private fun process(output: GestureOutput, allowEdgeBack: Boolean = false) {
        output.signals.forEach { signal ->
            val point = (signal as? GestureSignal.Press)?.point ?: gestureState.startPoint
            val edge = resolvePlayerEdge(point, width, edgeBackEnabled, edgeBackWidthPx)
            val context = PlayerGestureContext(
                width, height, edge, edgeBackThresholdPx,
                positionProvider?.invoke() ?: currentPosition,
                durationProvider?.invoke()?.coerceAtLeast(0L) ?: videoDuration,
                interactionEnabled, speedMultiplier,
            )
            val result = reducePlayerGesture(gestureState, signal, context, configuration.scaledTouchSlop.toFloat())
            gestureState = result.state
            result.actions.forEach { action ->
                if (action != PlayerGestureAction.EdgeBack || allowEdgeBack) {
                    dispatchPlayerAction(action, gestureListener) { performClick() }
                }
            }
        }
        deadlineCallback?.let(deadlineHandler::removeCallbacks)
        deadlineCallback = null
        output.deadlines.firstOrNull()?.let { deadline ->
            val callback = Runnable {
                process(kernel.accept(GestureInput.Timeout(deadline.token, SystemClock.uptimeMillis())))
            }
            deadlineCallback = callback
            deadlineHandler.postDelayed(callback, (deadline.atMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
    }
}

private data class TouchTransition(
    val input: GestureInput? = null,
    val nextPointerId: Int? = null,
    val cancelReason: CancelReason? = null,
)

private fun resolveTouchInput(
    event: MotionEvent,
    activePointerId: Int?,
    interactionEnabled: Boolean,
): TouchTransition = when (event.actionMasked) {
    MotionEvent.ACTION_DOWN -> {
        val cancel = if (activePointerId != null) CancelReason.Superseded else null
        if (interactionEnabled) {
            val index = event.actionIndex
            val id = event.getPointerId(index)
            TouchTransition(GestureInput.Down(motionSample(event, index), event.eventTime), id, cancel)
        } else {
            TouchTransition(cancelReason = cancel)
        }
    }
    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP ->
        TouchTransition(cancelReason = CancelReason.Consumed)
    MotionEvent.ACTION_MOVE -> resolveMoveInput(event, activePointerId)
    MotionEvent.ACTION_UP -> resolveUpInput(event, activePointerId)
    MotionEvent.ACTION_CANCEL -> TouchTransition(cancelReason = CancelReason.Platform)
    else -> TouchTransition(nextPointerId = activePointerId)
}

private fun resolveMoveInput(event: MotionEvent, activePointerId: Int?): TouchTransition {
    val pointerId = activePointerId ?: return TouchTransition()
    val index = event.findPointerIndex(pointerId)
    return if (index < 0) TouchTransition(cancelReason = CancelReason.PointerLost)
    else TouchTransition(GestureInput.Move(listOf(motionSample(event, index)), event.eventTime), pointerId)
}

private fun resolveUpInput(event: MotionEvent, activePointerId: Int?): TouchTransition {
    val pointerId = activePointerId ?: return TouchTransition()
    val index = event.findPointerIndex(pointerId)
    return if (index < 0 || event.getPointerId(event.actionIndex) != pointerId) {
        TouchTransition(cancelReason = CancelReason.PointerLost)
    } else {
        TouchTransition(GestureInput.Up(motionSample(event, index), event.eventTime, VelocityPx(0f, 0f)), null)
    }
}

private fun motionSample(event: MotionEvent, index: Int) = PointerSample(
    event.getPointerId(index).toLong(), PointPx(event.getX(index), event.getY(index)),
)

private fun resolvePlayerEdge(point: PointPx, width: Int, enabled: Boolean, edgeWidthPx: Int): Edge = when {
    !enabled -> Edge.None
    point.x <= edgeWidthPx -> Edge.Left
    point.x >= width - edgeWidthPx -> Edge.Right
    else -> Edge.None
}

private fun dispatchPlayerDoubleTap(
    action: PlayerGestureAction.DoubleTap,
    listener: GesturePlayerView.GestureListener?,
) {
    val zone = when (action.zone) {
        PlayerTapZone.Previous -> GesturePlayerView.DoubleTapZone.PREVIOUS
        PlayerTapZone.Next -> GesturePlayerView.DoubleTapZone.NEXT
        PlayerTapZone.CenterTop -> GesturePlayerView.DoubleTapZone.CENTER_TOP
        PlayerTapZone.CenterBottom -> GesturePlayerView.DoubleTapZone.CENTER_BOTTOM
    }
    listener?.onDoubleTap(zone, action.xFraction, action.yFraction)
}

private fun dispatchPlayerAction(
    action: PlayerGestureAction,
    listener: GesturePlayerView.GestureListener?,
    onClick: () -> Unit,
) {
    when (action) {
        PlayerGestureAction.Click -> onClick()
        is PlayerGestureAction.DoubleTap -> dispatchPlayerDoubleTap(action, listener)
        is PlayerGestureAction.SeekStarted -> listener?.onSeekStarted(action.anchorMs)
        is PlayerGestureAction.SeekPreview -> listener?.onSeekOverlay(action.targetMs, action.durationMs)
        is PlayerGestureAction.SeekCommit -> listener?.onSeekTo(action.offsetMs, action.baseMs)
        PlayerGestureAction.SeekCancel -> listener?.onSeekCancelled()
        PlayerGestureAction.VolumeStart -> listener?.onVolumeGestureStart()
        is PlayerGestureAction.VolumeChange -> listener?.onVolumeChanged(action.totalDelta)
        is PlayerGestureAction.BrightnessChange -> listener?.onBrightnessChanged(action.delta)
        is PlayerGestureAction.BoostStart -> {
            listener?.onLongPressSpeedOverlay(action.multiplier)
            listener?.onSpeedUpChanged(true)
        }
        PlayerGestureAction.BoostEnd -> {
            listener?.onSpeedUpChanged(false)
            listener?.onHideOverlay()
        }
        PlayerGestureAction.EdgeBack -> listener?.onEdgeBack()
    }
}

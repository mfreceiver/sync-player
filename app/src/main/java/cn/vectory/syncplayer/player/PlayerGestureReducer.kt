package cn.vectory.syncplayer.player

import cn.vectory.syncplayer.ui.gesture.Axis
import cn.vectory.syncplayer.ui.gesture.Edge
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import kotlin.math.abs

private const val EDGE_DOMINANCE = 1.5f

internal fun reducePlayerGesture(
    state: PlayerGestureState,
    event: GestureSignal,
    context: PlayerGestureContext,
    verticalThresholdPx: Float = context.edgeThresholdPx,
): PlayerGestureResult {
    return when {
        event is GestureSignal.AllUp -> finishGesture(state, PlayerGesturePhase.Idle)
        state.phase is PlayerGesturePhase.SuppressedUntilUp -> result(state)
        event is GestureSignal.Multi && state.phase !is PlayerGesturePhase.Idle ->
            finishGesture(state, PlayerGesturePhase.SuppressedUntilUp)
        !context.enabled -> finishGesture(state, PlayerGesturePhase.SuppressedUntilUp)
        else -> dispatchGesture(state, event, context, verticalThresholdPx)
    }
}

private fun dispatchGesture(
    state: PlayerGestureState, event: GestureSignal, context: PlayerGestureContext, verticalThresholdPx: Float,
): PlayerGestureResult = when (event) {
        is GestureSignal.Press -> press(state, event, context)
        is GestureSignal.DragStart -> startDrag(state, event, context, verticalThresholdPx)
        is GestureSignal.Drag -> drag(state, event.point, context, verticalThresholdPx)
        is GestureSignal.DragEnd -> endDrag(state)
        is GestureSignal.Cancelled -> finishGesture(state, PlayerGesturePhase.Idle)
        is GestureSignal.HoldStart -> startHold(state, context)
        GestureSignal.HoldEnd -> if (state.phase is PlayerGesturePhase.Boosting) {
            finishGesture(state, PlayerGesturePhase.Idle)
        } else {
            result(state)
        }
        is GestureSignal.SingleTap -> playerTap(state, PlayerGestureAction.Click)
        is GestureSignal.DoubleTap -> playerTap(state, playerDoubleTap(event.point, context))
        is GestureSignal.Multi, is GestureSignal.Reanchor, GestureSignal.AllUp -> result(state)
    }

private fun result(state: PlayerGestureState, vararg actions: PlayerGestureAction) =
    PlayerGestureResult(state, actions.toList())

private fun finishGesture(state: PlayerGestureState, phase: PlayerGesturePhase): PlayerGestureResult {
    val next = state.copy(phase = phase)
    return when (state.phase) {
        is PlayerGesturePhase.Seeking -> result(next, PlayerGestureAction.SeekCancel)
        PlayerGesturePhase.Boosting -> result(next, PlayerGestureAction.BoostEnd)
        else -> result(next)
    }
}

private fun press(
    state: PlayerGestureState,
    event: GestureSignal.Press,
    context: PlayerGestureContext,
): PlayerGestureResult {
    if (state.phase !is PlayerGesturePhase.Idle) return result(state)
    val phase = if (context.edge == Edge.None) {
        PlayerGesturePhase.Pending
    } else {
        PlayerGesturePhase.EdgePending(context.edge)
    }
    return result(state.copy(phase = phase, startPoint = event.point, lastPoint = event.point))
}

private fun startDrag(
    state: PlayerGestureState,
    event: GestureSignal.DragStart,
    context: PlayerGestureContext,
    verticalThresholdPx: Float,
): PlayerGestureResult {
    return when {
        state.phase !is PlayerGesturePhase.Pending && state.phase !is PlayerGesturePhase.EdgePending -> result(state)
        event.axis == Axis.Vertical -> startVertical(state, event.point, context)
        state.phase is PlayerGesturePhase.EdgePending -> edgeMove(state, event.point, context, verticalThresholdPx)
        context.durationMs <= 0L -> result(state.copy(phase = PlayerGesturePhase.SuppressedUntilUp))
        else -> {
            val base = context.positionMs.coerceAtLeast(0L)
            val phase = PlayerGesturePhase.Seeking(
                base, context.durationMs, context.widthPx.coerceAtLeast(1), event.point.x, event.point.x, base,
            )
            result(state.copy(phase = phase, lastPoint = event.point),
                PlayerGestureAction.SeekStarted(base, context.durationMs))
        }
    }
}

private fun startVertical(
    state: PlayerGestureState, point: PointPx, context: PlayerGestureContext,
): PlayerGestureResult {
    val left = state.startPoint.x < context.widthPx / 2f
    val phase = if (left) PlayerGesturePhase.Brightness else PlayerGesturePhase.Volume
    val next = state.copy(phase = phase, lastPoint = point)
    val delta = (state.startPoint.y - point.y) / context.heightPx.coerceAtLeast(1)
    return if (left) {
        result(next, PlayerGestureAction.BrightnessChange(delta))
    } else {
        result(next, PlayerGestureAction.VolumeStart, PlayerGestureAction.VolumeChange(delta))
    }
}

private fun edgeMove(
    state: PlayerGestureState, point: PointPx, context: PlayerGestureContext, verticalThresholdPx: Float,
): PlayerGestureResult {
    val edge = (state.phase as PlayerGesturePhase.EdgePending).edge
    val dx = point.x - state.startPoint.x
    val dy = point.y - state.startPoint.y
    val inward = when (edge) {
        Edge.Left -> dx > 0f
        Edge.Right -> dx < 0f
        Edge.None -> false
    }
    val next = state.copy(lastPoint = point)
    return when {
        abs(dy) > abs(dx) && abs(dy) > verticalThresholdPx -> startVertical(state, point, context)
        !inward && dx != 0f -> result(next.copy(phase = PlayerGesturePhase.SuppressedUntilUp))
        inward && abs(dx) >= context.edgeThresholdPx && abs(dx) > abs(dy) * EDGE_DOMINANCE ->
            result(next.copy(phase = PlayerGesturePhase.EdgeBackCommitted), PlayerGestureAction.EdgeBack)
        else -> result(next)
    }
}

private fun drag(
    state: PlayerGestureState, point: PointPx, context: PlayerGestureContext, verticalThresholdPx: Float,
): PlayerGestureResult {
    val phase = state.phase
    val height = context.heightPx.coerceAtLeast(1).toFloat()
    val next = state.copy(lastPoint = point)
    return when (phase) {
        is PlayerGesturePhase.EdgePending -> edgeMove(state, point, context, verticalThresholdPx)
        is PlayerGesturePhase.Seeking -> {
            val target = resolveSegmentTargetMs(
                phase.lastX, point.x, phase.widthPx, phase.durationMs, phase.targetMs, 1f,
            )
            result(next.copy(phase = phase.copy(lastX = point.x, targetMs = target)),
                PlayerGestureAction.SeekPreview(target, phase.durationMs))
        }
        PlayerGesturePhase.Brightness ->
            result(next, PlayerGestureAction.BrightnessChange((state.lastPoint.y - point.y) / height))
        PlayerGesturePhase.Volume ->
            result(next, PlayerGestureAction.VolumeChange((state.startPoint.y - point.y) / height))
        else -> result(state)
    }
}

private fun endDrag(state: PlayerGestureState): PlayerGestureResult {
    val phase = state.phase
    return if (phase is PlayerGesturePhase.Seeking) {
        val offset = (phase.targetMs - phase.baseMs).coerceIn(-phase.baseMs, phase.durationMs - phase.baseMs)
        result(state.copy(phase = PlayerGesturePhase.Idle), PlayerGestureAction.SeekCommit(offset, phase.baseMs))
    } else {
        finishGesture(state, PlayerGesturePhase.Idle)
    }
}

private fun startHold(state: PlayerGestureState, context: PlayerGestureContext): PlayerGestureResult =
    if (state.phase is PlayerGesturePhase.Pending) {
        result(state.copy(phase = PlayerGesturePhase.Boosting), PlayerGestureAction.BoostStart(context.boostMultiplier))
    } else {
        result(state)
    }

package cn.vectory.syncplayer.ui.gesture

import kotlin.math.hypot

internal class GestureKernel(private val policy: GesturePolicy) {
    private enum class State { Idle, Tracking, Dragging, Holding, Multi, Reanchored }
    private val axisResolver = AxisResolver(policy)
    private val taps = TapArbiter(policy)
    private var state = State.Idle
    private var pointerId = 0L
    private var origin = PointPx(0f, 0f)
    private var previous = origin
    private var eligible = false

    fun accept(input: GestureInput): GestureOutput {
        val signals = mutableListOf<GestureSignal>()
        when (input) {
            is GestureInput.Cancel -> return reset(input.reason)
            is GestureInput.Down -> {
                if (state != State.Idle) return reset(CancelReason.Superseded)
                pointerId = input.pointer.id
                origin = input.pointer.point
                previous = origin
                eligible = true
                state = State.Tracking
                signals.addAll(taps.down(origin, input.timeMs))
                signals.add(GestureSignal.Press(origin))
            }
            is GestureInput.Move -> updatePointers(input.pointers, signals)
            is GestureInput.PointerSetChanged -> updatePointers(input.pointers, signals)
            is GestureInput.Up -> {
                if (state != State.Idle && state != State.Multi && input.pointer.id == pointerId) {
                    if (state == State.Tracking || state == State.Reanchored) {
                        updatePointers(listOf(input.pointer), signals)
                    }
                    if (state == State.Dragging) {
                        dragTo(input.pointer.point, signals)
                        signals.add(GestureSignal.DragEnd(input.velocity))
                    } else if (state == State.Holding || (state == State.Tracking && eligible)) {
                        signals.addAll(taps.up(input.pointer.point, input.timeMs))
                    }
                    state = State.Idle
                    signals.add(GestureSignal.AllUp)
                } else if (state != State.Idle && state != State.Multi) {
                    return reset(CancelReason.PointerLost)
                }
            }
            is GestureInput.Timeout -> {
                val result = taps.timeout(input.token, input.timeMs, previous)
                if (result.any { it is GestureSignal.HoldStart }) state = State.Holding
                signals.addAll(result)
            }
        }
        return GestureOutput(signals, listOfNotNull(taps.deadline))
    }

    private fun updatePointers(pointers: List<PointerSample>, signals: MutableList<GestureSignal>) {
        if (state == State.Idle) return
        if (pointers.isEmpty()) {
            taps.clear()
            state = State.Idle
            signals.add(GestureSignal.AllUp)
            return
        }
        if (pointers.size >= 2) {
            taps.clear()
            eligible = false
            state = State.Multi
            signals.add(GestureSignal.Multi(pointers))
            return
        }
        val pointer = pointers.single()
        if (state == State.Multi) {
            pointerId = pointer.id
            origin = pointer.point
            previous = origin
            state = State.Reanchored
            signals.add(GestureSignal.Reanchor(pointer))
            return
        }
        if (pointer.id != pointerId) {
            signals.addAll(reset(CancelReason.PointerLost).signals)
            return
        }
        if (state == State.Dragging) {
            dragTo(pointer.point, signals)
        } else if (state == State.Tracking || state == State.Reanchored) {
            val delta = PointPx(pointer.point.x - origin.x, pointer.point.y - origin.y)
            if (hypot(delta.x, delta.y) > policy.touchSlopPx) {
                eligible = false
                taps.clear()
            }
            val axis = axisResolver.resolve(delta)
            if (axis != null) {
                state = State.Dragging
                signals.add(GestureSignal.DragStart(axis, origin, pointer.point, axisResolver.effectiveDelta(delta)))
            }
            previous = pointer.point
        }
    }

    private fun dragTo(point: PointPx, signals: MutableList<GestureSignal>) {
        if (point != previous) {
            signals.add(GestureSignal.Drag(point, PointPx(point.x - previous.x, point.y - previous.y)))
            previous = point
        }
    }

    fun reset(reason: CancelReason): GestureOutput {
        state = State.Idle
        eligible = false
        taps.clear()
        return GestureOutput(listOf(GestureSignal.Cancelled(reason)), emptyList())
    }
}

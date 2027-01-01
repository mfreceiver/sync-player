package cn.vectory.syncplayer.ui.gesture

import kotlin.math.hypot

internal class TapArbiter(private val policy: GesturePolicy) {
    private enum class State { Idle, Pending, Awaiting, SecondPending, Holding }
    private var state = State.Idle
    private var firstDownPoint = PointPx(0f, 0f)
    private var firstPoint = PointPx(0f, 0f)
    private var firstUpMs = 0L
    private var nextToken = 0L
    var deadline: GestureDeadline? = null
        private set

    private fun schedule(atMs: Long) {
        nextToken += 1
        deadline = GestureDeadline(nextToken, atMs)
    }

    fun down(point: PointPx, timeMs: Long): List<GestureSignal> {
        val signals = settleDue(timeMs, point).toMutableList()
        if (state == State.Awaiting) {
            val distance = hypot(point.x - firstPoint.x, point.y - firstPoint.y)
            val elapsed = timeMs - firstUpMs
            if (distance > policy.doubleTapSlopPx || elapsed < policy.doubleTapMinMs ||
                elapsed >= policy.doubleTapTimeoutMs
            ) {
                signals.add(GestureSignal.SingleTap(firstPoint))
                state = State.Pending
                firstDownPoint = point
            } else {
                state = State.SecondPending
            }
        } else {
            state = State.Pending
            firstDownPoint = point
        }
        deadline = null
        policy.longPressTimeoutMs?.let { schedule(timeMs + it) }
        return signals
    }

    fun up(point: PointPx, timeMs: Long): List<GestureSignal> {
        val settled = settleDue(timeMs, point)
        val released = when (state) {
            State.Pending -> {
                firstPoint = point
                firstUpMs = timeMs
                state = State.Awaiting
                schedule(timeMs + policy.doubleTapTimeoutMs)
                emptyList()
            }
            State.SecondPending -> {
                clear()
                listOf(GestureSignal.DoubleTap(firstDownPoint))
            }
            State.Holding -> {
                clear()
                listOf(GestureSignal.HoldEnd)
            }
            else -> emptyList()
        }
        return settled + released
    }

    fun settleDue(timeMs: Long, point: PointPx): List<GestureSignal> {
        val current = deadline ?: return emptyList()
        return if (timeMs >= current.atMs) timeout(current.token, timeMs, point) else emptyList()
    }

    fun timeout(token: Long, timeMs: Long, point: PointPx): List<GestureSignal> {
        val current = deadline ?: return emptyList()
        if (current.token != token || timeMs < current.atMs) return emptyList()
        return when (state) {
            State.Awaiting -> {
                val signal = GestureSignal.SingleTap(firstPoint)
                clear()
                listOf(signal)
            }
            State.Pending, State.SecondPending -> {
                state = State.Holding
                deadline = null
                listOf(GestureSignal.HoldStart(point))
            }
            else -> emptyList()
        }
    }

    fun clear() {
        state = State.Idle
        deadline = null
    }
}

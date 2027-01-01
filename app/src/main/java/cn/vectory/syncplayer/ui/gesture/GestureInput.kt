package cn.vectory.syncplayer.ui.gesture

internal data class PointPx(val x: Float, val y: Float)
internal data class PointerSample(val id: Long, val point: PointPx)
internal data class VelocityPx(val x: Float, val y: Float)
internal enum class Axis { Horizontal, Vertical }
internal enum class Edge { None, Left, Right }
internal enum class CancelReason {
    Platform, Consumed, PointerLost, GeometryChanged, MediaChanged, LifecycleStopped,
    Detached, Superseded, FocusLost, EngineError, Exiting,
}
internal sealed interface GestureInput {
    data class Down(val pointer: PointerSample, val timeMs: Long) : GestureInput
    data class Move(val pointers: List<PointerSample>, val timeMs: Long) : GestureInput
    data class Up(val pointer: PointerSample, val timeMs: Long, val velocity: VelocityPx) : GestureInput
    data class PointerSetChanged(val pointers: List<PointerSample>, val timeMs: Long) : GestureInput
    data class Cancel(val reason: CancelReason) : GestureInput
    data class Timeout(val token: Long, val timeMs: Long) : GestureInput
}
internal sealed interface GestureSignal {
    data class Press(val point: PointPx) : GestureSignal
    data class DragStart(
        val axis: Axis,
        val origin: PointPx,
        val point: PointPx,
        val initialDelta: PointPx,
    ) : GestureSignal
    data class Drag(val point: PointPx, val delta: PointPx) : GestureSignal
    data class DragEnd(val velocity: VelocityPx) : GestureSignal
    data class Multi(val pointers: List<PointerSample>) : GestureSignal
    data class Reanchor(val pointer: PointerSample) : GestureSignal
    data class SingleTap(val point: PointPx) : GestureSignal
    data class DoubleTap(val point: PointPx) : GestureSignal
    data class HoldStart(val point: PointPx) : GestureSignal
    data object HoldEnd : GestureSignal
    data object AllUp : GestureSignal
    data class Cancelled(val reason: CancelReason) : GestureSignal
}
internal data class GestureDeadline(val token: Long, val atMs: Long)
internal data class GestureOutput(val signals: List<GestureSignal>, val deadlines: List<GestureDeadline>)

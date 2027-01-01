package cn.vectory.syncplayer.ui.gesture

import kotlin.math.abs
import kotlin.math.hypot

internal class AxisResolver(private val policy: GesturePolicy) {
    fun resolve(delta: PointPx): Axis? {
        val x = abs(delta.x)
        val y = abs(delta.y)
        val distance = hypot(x, y)
        if (distance <= policy.touchSlopPx) return null
        if (x >= policy.axisRatio * y) return Axis.Horizontal
        if (y >= policy.axisRatio * x) return Axis.Vertical
        if (distance < policy.touchSlopPx * policy.observationSlopFactor) return null
        return if (x > y || (x == y && policy.horizontalOnTie)) Axis.Horizontal else Axis.Vertical
    }

    fun effectiveDelta(delta: PointPx): PointPx {
        val distance = hypot(delta.x, delta.y)
        if (distance <= policy.touchSlopPx || distance == 0f) return PointPx(0f, 0f)
        val scale = (distance - policy.touchSlopPx) / distance
        return PointPx(delta.x * scale, delta.y * scale)
    }
}

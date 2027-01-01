package cn.vectory.syncplayer.ui.gesture

import kotlin.math.abs

internal fun filterVelocity(velocity: VelocityPx, minimum: Float, maximum: Float): VelocityPx {
    val min = if (minimum.isFinite()) minimum.coerceAtLeast(0f) else 0f
    val max = if (maximum.isFinite()) maximum.coerceAtLeast(0f) else 0f
    fun filter(value: Float): Float = when {
        !value.isFinite() || abs(value) <= min || max == 0f -> 0f
        else -> value.coerceIn(-max, max)
    }
    return VelocityPx(filter(velocity.x), filter(velocity.y))
}

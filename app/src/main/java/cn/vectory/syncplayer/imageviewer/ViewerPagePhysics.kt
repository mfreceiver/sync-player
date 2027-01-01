package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.gesture.VelocityPx
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

internal data class PageThresholds(
    val distancePx: Float,
    val minimumFlingDistancePx: Float,
    val minimumFlingVelocityPx: Float,
    val horizontalRatio: Float = 1.25f,
)

internal data class HorizontalResult(
    val contentX: Float,
    val rawPageX: Float,
)

internal sealed interface PageReleaseDecision {
    data class Turn(val direction: PageDirection) : PageReleaseDecision
    data class Boundary(val direction: PageDirection) : PageReleaseDecision
    data object Return : PageReleaseDecision
    data object None : PageReleaseDecision
}

/**
 * Splits one horizontal drag frame between in-image panning and page overscroll.
 *
 * [contentX] is clamped to [-safeBound, safeBound]; any remainder, including distance that
 * crosses an edge mid-frame, is preserved in [HorizontalResult.rawPageX] so a reversal first
 * cancels the overscroll before panning the content back.
 */
internal fun distributeHorizontal(
    contentX: Float,
    rawPageX: Float,
    deltaX: Float,
    boundX: Float,
): HorizontalResult {
    val safeBound = if (boundX.isFinite() && boundX > 0f) boundX else 0f
    val desired = contentX + rawPageX + deltaX
    val content = desired.coerceIn(-safeBound, safeBound)
    return HorizontalResult(contentX = content, rawPageX = desired - content)
}

internal fun resolvePageRelease(
    pageX: Float,
    velocity: VelocityPx,
    availability: PageAvailability,
    thresholds: PageThresholds,
): PageReleaseDecision {
    if (!pageX.isFinite() || pageX == 0f) return PageReleaseDecision.None
    val direction = if (pageX > 0f) PageDirection.Previous else PageDirection.Next
    val hasTarget = if (direction == PageDirection.Previous) availability.previous else availability.next
    val vx = velocity.x
    val vy = velocity.y
    val validVelocity = vx.isFinite() && vy.isFinite()
    val horizontalDominant = abs(vx) >= thresholds.horizontalRatio * abs(vy)
    val strongVelocity = validVelocity && abs(vx) >= thresholds.minimumFlingVelocityPx && horizontalDominant
    val oppositeSigns = sign(vx) * sign(pageX) < 0f
    if (strongVelocity && oppositeSigns) return PageReleaseDecision.Return
    val byDistance = abs(pageX) >= thresholds.distancePx
    val sameDirection = sign(vx) * sign(pageX) > 0f
    val byFling = abs(pageX) >= thresholds.minimumFlingDistancePx && sameDirection && strongVelocity
    if (!(byDistance || byFling)) return PageReleaseDecision.Return
    return if (hasTarget) {
        PageReleaseDecision.Turn(direction)
    } else {
        PageReleaseDecision.Boundary(direction)
    }
}

internal fun resistedDistance(raw: Float, limit: Float): Float {
    if (!raw.isFinite() || raw == 0f) return 0f
    if (!limit.isFinite() || limit <= 0f) return 0f
    return sign(raw) * limit * (1f - exp(-abs(raw) / limit))
}

internal fun boundaryResistanceLimit(widthPx: Float, density: Float): Float {
    val width = widthPx.safePositive()
    val safeDensity = density.safePositive()
    return min(72f * safeDensity, width * 0.18f).coerceAtLeast(0f)
}

internal fun pageThresholds(
    widthPx: Float,
    density: Float,
    touchSlopPx: Float,
    minimumFlingPx: Float,
): PageThresholds {
    val width = widthPx.safePositive()
    val safeDensity = density.safePositive()
    val distance = min(60f * safeDensity, width * 0.25f)
    val touchSlop = touchSlopPx.safePositive()
    val minimumFling = minimumFlingPx.safePositive()
    return PageThresholds(
        distancePx = distance,
        minimumFlingDistancePx = min(distance, max(16f * safeDensity, touchSlop)),
        minimumFlingVelocityPx = max(minimumFling, 600f * safeDensity),
        horizontalRatio = 1.25f,
    )
}

private fun Float.safePositive(): Float = if (isFinite() && this > 0f) this else 0f

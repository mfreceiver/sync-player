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
    val content = if (safeBound == 0f) 0f else desired.coerceIn(-safeBound, safeBound)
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
    val strongVelocity = isStrongHorizontalVelocity(velocity, thresholds)
    val sameSign = sign(velocity.x) * sign(pageX)
    val reversed = strongVelocity && sameSign < 0f
    val byDistance = abs(pageX) >= thresholds.distancePx
    val byFling = abs(pageX) >= thresholds.minimumFlingDistancePx && sameSign > 0f && strongVelocity
    return when {
        reversed || !(byDistance || byFling) -> PageReleaseDecision.Return
        hasTarget -> PageReleaseDecision.Turn(direction)
        else -> PageReleaseDecision.Boundary(direction)
    }
}

private fun isStrongHorizontalVelocity(velocity: VelocityPx, thresholds: PageThresholds): Boolean {
    val valid = velocity.x.isFinite() && velocity.y.isFinite()
    val horizontalDominant = abs(velocity.x) >= thresholds.horizontalRatio * abs(velocity.y)
    return valid && abs(velocity.x) >= thresholds.minimumFlingVelocityPx && horizontalDominant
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

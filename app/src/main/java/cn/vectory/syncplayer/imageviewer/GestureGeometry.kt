package cn.vectory.syncplayer.imageviewer

import kotlin.math.max
import kotlin.math.min

/**
 * Viewport and fitted content sizes a gesture runs against. Bounds are content-aware: an axis
 * whose scaled content is not wider than the viewport never pans, so no empty band is revealed.
 */
internal class GestureGeometry(val viewport: GestureSize, val content: GestureSize) {
    /** Viewport centre in surface coordinates; the anchor of centre-based (accessibility) zooms. */
    val center = GesturePoint(viewport.width / 2f, viewport.height / 2f)

    fun bounds(scale: Float) = PanBounds(
        maxX = max(0f, (scale * content.width - viewport.width) / 2f),
        maxY = max(0f, (scale * content.height - viewport.height) / 2f),
    )

    fun clamp(state: ZoomPanState): ZoomPanState {
        val bounds = bounds(state.scale)
        return state.copy(
            offsetX = state.offsetX.coerceIn(-bounds.maxX, bounds.maxX),
            offsetY = state.offsetY.coerceIn(-bounds.maxY, bounds.maxY),
        )
    }

    /**
     * True when a horizontal drag of [dx] pixels would reveal content that is not on screen yet:
     * a leftward drag moves the content left (revealing its right side) until [ZoomPanState.offsetX]
     * reaches -[PanBounds.maxX], and vice versa.
     */
    fun canPanHorizontally(state: ZoomPanState, dx: Float): Boolean {
        val bounds = bounds(state.scale)
        val revealsRight = dx < 0f && state.offsetX > -bounds.maxX
        val revealsLeft = dx > 0f && state.offsetX < bounds.maxX
        return bounds.maxX > 0f && (revealsRight || revealsLeft)
    }

    /**
     * One pinch frame. Keeps the content under the previous finger midpoint still while the span
     * changes, then follows the midpoint shift. All points are in surface coordinates.
     */
    fun pinch(
        state: ZoomPanState,
        previousA: GesturePoint,
        previousB: GesturePoint,
        a: GesturePoint,
        b: GesturePoint,
    ): ZoomPanState {
        val previousSpan = previousA.distanceTo(previousB)
        if (previousSpan <= 0f) return state
        val ratio = (a.distanceTo(b) / previousSpan)
            .coerceIn(ImageViewerZoom.MinPinchRatio, ImageViewerZoom.MaxPinchRatio)
        val zoomed = anchoredZoom(
            state,
            GesturePoint((previousA.x + previousB.x) / 2f, (previousA.y + previousB.y) / 2f),
            state.scale * ratio,
        )
        val shiftX = (a.x + b.x) / 2f - (previousA.x + previousB.x) / 2f
        val shiftY = (a.y + b.y) / 2f - (previousA.y + previousB.y) / 2f
        return clamp(zoomed.copy(offsetX = zoomed.offsetX + shiftX, offsetY = zoomed.offsetY + shiftY))
    }

    /**
     * Zooms to [targetScale] (clamped to the supported range) while keeping the content under the
     * surface point [focal] stationary, then clamps the pan to the content bounds.
     */
    fun anchoredZoom(state: ZoomPanState, focal: GesturePoint, targetScale: Float): ZoomPanState {
        val target = targetScale.coerceIn(ImageViewerZoom.MinScale, ImageViewerZoom.MaxScale)
        val ratio = target / state.scale.coerceAtLeast(ImageViewerZoom.MinScale)
        return clamp(
            ZoomPanState(
                scale = target,
                offsetX = state.offsetX * ratio + (1f - ratio) * (focal.x - center.x),
                offsetY = state.offsetY * ratio + (1f - ratio) * (focal.y - center.y),
            ),
        )
    }

    /** Double-tap destination: zoomed → rest; at rest → zoom in around the tapped point. */
    fun doubleTapTarget(state: ZoomPanState, focal: GesturePoint): ZoomPanState =
        if (state.scale > ImageViewerZoom.MinScale) {
            ZoomPanState()
        } else {
            anchoredZoom(state, focal, ImageViewerZoom.DoubleTapScale)
        }

    companion object {
        /** Geometry of a viewport showing [intrinsic] with ContentScale.Fit. */
        fun of(viewport: GestureSize, intrinsic: GestureSize?): GestureGeometry =
            GestureGeometry(viewport, fitContentSize(viewport, intrinsic))
    }
}

/** Fitted (ContentScale.Fit) size; unknown or degenerate sizes fall back to the viewport. */
internal fun fitContentSize(viewport: GestureSize, intrinsic: GestureSize?): GestureSize {
    if (!viewport.isUsable()) return viewport
    val usable = intrinsic?.takeIf { it.isUsable() } ?: return viewport
    val factor = min(viewport.width / usable.width, viewport.height / usable.height)
    return GestureSize(usable.width * factor, usable.height * factor)
}

private fun GestureSize.isUsable(): Boolean = width > 0f && height > 0f

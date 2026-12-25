package cn.vectory.syncplayer.imageviewer

import kotlin.math.sqrt

/** Pixel size of a rectangle; free of Compose types so the gesture maths stays unit-testable. */
internal data class GestureSize(val width: Float, val height: Float)

/** Pixel position relative to the top-left corner of the gesture surface. */
internal data class GesturePoint(val x: Float, val y: Float) {
    operator fun minus(other: GesturePoint) = GesturePoint(x - other.x, y - other.y)

    companion object {
        val Zero = GesturePoint(0f, 0f)
    }
}

internal fun GesturePoint.distanceTo(other: GesturePoint): Float =
    sqrt((x - other.x) * (x - other.x) + (y - other.y) * (y - other.y))

/** One pressed pointer of a pointer event, identified by its pointer id. */
internal data class GestureSample(val id: Long, val point: GesturePoint)

/** Scale and translation of the image relative to its fitted (ContentScale.Fit) rest position. */
internal data class ZoomPanState(
    val scale: Float = ImageViewerZoom.MinScale,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
)

internal object ImageViewerZoom {
    const val MinScale = 1f
    const val MaxScale = 5f
    const val DoubleTapScale = 2.5f
    const val AccessibilityFactor = 2f

    /** Per-event pinch ratio limits: crossed or jittering fingers must not jump the scale. */
    const val MinPinchRatio = 0.5f
    const val MaxPinchRatio = 2f
}

/** How far the scaled content may travel from the viewport centre on each axis. */
internal data class PanBounds(val maxX: Float, val maxY: Float)

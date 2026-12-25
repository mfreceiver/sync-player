package cn.vectory.syncplayer.imageviewer

import kotlin.math.abs
import kotlin.math.max

/** Shared fixture: a 1000×2000 surface showing content that exactly fits it, centred origin. */
internal val TestViewport = GestureSize(1000f, 2000f)

internal val TestOrigin = GesturePoint(500f, 1000f)

internal val TestThresholds = GestureThresholds(touchSlop = 20f, pagingDistance = 200f, dismissDistance = 300f)

internal const val EPSILON = 0.001f

private const val DRAG_STEP = 25f

internal fun testGeometry(content: GestureSize = TestViewport): GestureGeometry =
    GestureGeometry(TestViewport, content)

internal fun testPipeline(
    start: ZoomPanState = ZoomPanState(),
    content: GestureSize = TestViewport,
): ImageViewerGesturePipeline = ImageViewerGesturePipeline(testGeometry(content), TestThresholds, start)

/** Two fingers ([left], [right]) at the origin's height, as one pointer event. */
internal fun pinchSamples(left: Float, right: Float): List<GestureSample> = listOf(
    GestureSample(1L, GesturePoint(left, TestOrigin.y)),
    GestureSample(2L, GesturePoint(right, TestOrigin.y)),
)

/**
 * One single-finger drag from the origin by ([dx], [dy]), in steps just above the touch slop so
 * the direction locks on the first step. Returns the last frame of the gesture.
 */
internal fun ImageViewerGesturePipeline.dragBy(dx: Float, dy: Float): GestureFrame {
    start(id = 1L, point = TestOrigin)
    val steps = max(1, (max(abs(dx), abs(dy)) / DRAG_STEP).toInt())
    var frame = move(listOf(GestureSample(1L, TestOrigin)))
    repeat(steps) { index ->
        val progress = (index + 1).toFloat() / steps
        val x = TestOrigin.x + dx * progress
        val y = TestOrigin.y + dy * progress
        frame = move(listOf(GestureSample(1L, GesturePoint(x, y))))
    }
    return frame
}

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

internal class ReducerHarness(
    initial: ZoomPanState = ZoomPanState(),
    var context: ViewerGestureContext = reducerContext(),
    touchSlop: Float = 0f,
) {
    private val kernel = cn.vectory.syncplayer.ui.gesture.GestureKernel(
        cn.vectory.syncplayer.ui.gesture.GesturePolicy(touchSlop, 30f, 40L, 300L, null),
    )
    var state = ViewerGestureState(transform = ViewerTransform(zoom = initial))
    val actions = mutableListOf<ViewerAction>()
    private var time = 0L
    private var current = sample(1L, 500f, 1000f)

    fun feed(input: cn.vectory.syncplayer.ui.gesture.GestureInput) {
        kernel.accept(input).signals.forEach { signal ->
            val result = reduceViewerGesture(state, signal, context)
            state = result.state
            actions.addAll(result.actions)
        }
    }

    fun down(x: Float = 500f, y: Float = 1000f) {
        current = sample(1L, x, y)
        feed(cn.vectory.syncplayer.ui.gesture.GestureInput.Down(current, time++))
    }

    fun move(x: Float, y: Float) {
        current = sample(current.id, x, y)
        pointers(current)
    }

    fun pointers(vararg pointers: cn.vectory.syncplayer.ui.gesture.PointerSample) {
        if (pointers.size == 1) current = pointers.single()
        feed(cn.vectory.syncplayer.ui.gesture.GestureInput.Move(pointers.toList(), time++))
    }

    fun up(velocity: cn.vectory.syncplayer.ui.gesture.VelocityPx = zeroVelocity) {
        feed(cn.vectory.syncplayer.ui.gesture.GestureInput.Up(current, time++, velocity))
    }
}

internal val zeroVelocity = cn.vectory.syncplayer.ui.gesture.VelocityPx(0f, 0f)
internal fun sample(id: Long, x: Float, y: Float) =
    cn.vectory.syncplayer.ui.gesture.PointerSample(id, cn.vectory.syncplayer.ui.gesture.PointPx(x, y))

internal fun reducerContext(
    ready: Boolean = true,
    availability: PageAvailability = PageAvailability(true, true),
    pageVelocity: cn.vectory.syncplayer.ui.gesture.VelocityPx = zeroVelocity,
    content: GestureSize = TestViewport,
) = ViewerGestureContext(
    testGeometry(content), ready, availability, PageThresholds(200f, 30f, 600f), 300f, pageVelocity,
)

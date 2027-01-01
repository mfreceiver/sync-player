package cn.vectory.syncplayer.imageviewer

/** Shared fixture: a 1000×2000 surface showing content that exactly fits it, centred origin. */
internal val TestViewport = GestureSize(1000f, 2000f)

internal val TestOrigin = GesturePoint(500f, 1000f)

internal const val EPSILON = 0.001f

internal fun testGeometry(content: GestureSize = TestViewport): GestureGeometry =
    GestureGeometry(TestViewport, content)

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

package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomedViewerGestureTest {
    private val zoomed = ZoomPanState(scale = 2f)

    @Test fun panAndPageHandoff() {
        val h = ReducerHarness(zoomed)
        h.down(); h.move(200f, 1000f)
        assertEquals(-300f, h.state.transform.zoom.offsetX, EPSILON)
        h.move(-225f, 1000f)
        assertEquals(-500f, h.state.transform.zoom.offsetX, EPSILON)
        assertEquals(-225f, h.state.transform.rawPageX, EPSILON)
        h.up()
        assertEquals(listOf(ViewerAction.Turn(PageDirection.Next)), h.actions)
    }

    @Test fun reversingFromEdgeConsumesOverscrollBeforePan() {
        val h = ReducerHarness(zoomed.copy(offsetX = -500f))
        h.down(); h.move(400f, 1000f); h.move(550f, 1000f)
        assertEquals(0f, h.state.transform.rawPageX, EPSILON)
        assertEquals(-450f, h.state.transform.zoom.offsetX, EPSILON)
    }

    @Test fun verticalPanAndNarrowAxis() {
        val vertical = ReducerHarness(zoomed)
        vertical.down(); vertical.move(500f, 1300f); vertical.up()
        assertEquals(300f, vertical.state.transform.zoom.offsetY, EPSILON)
        assertEquals(listOf(ViewerAction.Glide(zeroVelocity)), vertical.actions)
        val narrow = ReducerHarness(zoomed, reducerContext(content = GestureSize(400f, 2000f)))
        narrow.down(); narrow.move(400f, 1000f); narrow.up()
        assertEquals(listOf(ViewerAction.Return), narrow.actions)
    }

    @Test fun pinchInterruptsPageAndRemainingFingerPans() {
        val h = ReducerHarness()
        h.down(); h.move(400f, 1000f)
        h.pointers(sample(1L, 400f, 1000f), sample(2L, 600f, 1000f))
        assertEquals(listOf(ViewerAction.Return), h.actions)
        h.pointers(sample(1L, 300f, 1000f), sample(2L, 700f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(1L, 0f, 1000f), sample(2L, 1000f, 1000f))
        assertEquals(4f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(2L, 700f, 1000f)); h.move(600f, 1000f)
        assertEquals(-100f, h.state.transform.zoom.offsetX, EPSILON)
        h.up()
        assertEquals(listOf(ViewerAction.Return, ViewerAction.Glide(zeroVelocity)), h.actions)
    }
}

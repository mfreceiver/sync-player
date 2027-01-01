package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewerGesturePipelineTest {
    @Test fun touchSlopIsExcludedFromTheFirstDrag() {
        val h = ReducerHarness(touchSlop = 20f)
        h.down(); h.move(515f, 1000f)
        assertEquals(ViewerPhase.Idle, h.state.phase)
        h.move(715f, 1000f)
        assertEquals(195f, h.state.transform.rawPageX, EPSILON)
        h.up()
        assertEquals(listOf(ViewerAction.Return), h.actions)
    }

    @Test fun shortHorizontalDragReturns() {
        val h = ReducerHarness()
        h.down(); h.move(350f, 1000f); h.up()
        assertEquals(listOf(ViewerAction.Return), h.actions)
    }

    @Test fun horizontalDragTurnsExactlyOnceInEitherDirection() {
        for ((x, direction) in listOf(250f to PageDirection.Next, 750f to PageDirection.Previous)) {
            val h = ReducerHarness()
            h.down(); h.move(x, 1000f); h.up()
            assertEquals(listOf(ViewerAction.Turn(direction)), h.actions)
        }
    }

    @Test fun pullAndUpwardDrag() {
        val short = ReducerHarness()
        short.down(); short.move(500f, 1200f); short.up()
        assertEquals(listOf(ViewerAction.Return), short.actions)
        val dismiss = ReducerHarness()
        dismiss.down(); dismiss.move(500f, 1400f); dismiss.up()
        assertEquals(listOf(ViewerAction.Dismiss), dismiss.actions)
        val up = ReducerHarness()
        up.down(); up.move(500f, 600f); up.up()
        assertTrue(up.actions.isEmpty())
    }

    @Test fun tapIsDeferredAndResolvedByKernel() {
        val h = ReducerHarness()
        h.down(); h.up()
        h.feed(cn.vectory.syncplayer.ui.gesture.GestureInput.Timeout(1L, 500L))
        assertEquals(listOf(ViewerAction.ToggleControls), h.actions)
    }
}

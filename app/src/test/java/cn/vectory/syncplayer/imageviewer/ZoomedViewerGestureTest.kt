package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gestures on a zoomed image: pan inside the content, page or flip only past its edge. */
class ZoomedViewerGestureTest {
    private val zoomed = ZoomPanState(scale = 2f)

    @Test fun horizontalDragInsideBoundsPansWithoutPaging() {
        val pipeline = testPipeline(zoomed)
        val frame = pipeline.dragBy(-300f, 0f)
        assertEquals(GestureLock.Pan, pipeline.lock)
        assertEquals(zoomed.copy(offsetX = -300f), frame.zoom)
        assertEquals(0f, frame.edgeDragX, EPSILON)
        assertFalse(frame.dragging)
        assertTrue(pipeline.release().actions.isEmpty())
    }

    @Test fun dragBackFromTheRightEdgePansTowardTheLeftAgain() {
        val pipeline = testPipeline(zoomed.copy(offsetX = -500f))
        val frame = pipeline.dragBy(300f, 0f)
        assertEquals(GestureLock.Pan, pipeline.lock)
        assertEquals(zoomed.copy(offsetX = -200f), frame.zoom)
        assertEquals(0f, frame.edgeDragX, EPSILON)
    }

    @Test fun dragPastTheEdgeAccumulatesOverscrollAndFlipsThePage() {
        val pipeline = testPipeline(zoomed)
        val frame = pipeline.dragBy(-725f, 0f)
        assertEquals(GestureLock.Pan, pipeline.lock)
        assertEquals(zoomed.copy(offsetX = -500f), frame.zoom)
        assertEquals(-225f, frame.edgeDragX, EPSILON)
        assertEquals(
            listOf(ViewerGestureAction.Next, ViewerGestureAction.Settle),
            pipeline.release().actions,
        )
    }

    @Test fun reversingOverscrollUnwindsBeforePanningAndCancelsFlip() {
        val pipeline = testPipeline(zoomed)
        pipeline.dragBy(-725f, 0f)
        val back = pipeline.move(listOf(GestureSample(1L, GesturePoint(0f, TestOrigin.y))))
        assertEquals(-500f, back.zoom.offsetX, EPSILON)
        assertEquals(0f, back.edgeDragX, EPSILON)
        assertTrue(back.dragging)
        assertTrue(pipeline.release().actions.isEmpty())
    }

    @Test fun verticalDragPansWhenZoomedInsteadOfDismissing() {
        val pipeline = testPipeline(zoomed)
        val frame = pipeline.dragBy(0f, 300f)
        assertEquals(GestureLock.Pan, pipeline.lock)
        assertEquals(zoomed.copy(offsetY = 300f), frame.zoom)
        assertEquals(0f, frame.pullY, EPSILON)
        assertTrue(pipeline.release().actions.isEmpty())
    }

    @Test fun narrowAxisOfAWideImagePagesInsteadOfPanning() {
        val pipeline = testPipeline(zoomed, content = GestureSize(400f, 2000f))
        val frame = pipeline.dragBy(-100f, 0f)
        assertEquals(GestureLock.Paging, pipeline.lock)
        assertEquals(-100f, frame.edgeDragX, EPSILON)
        assertEquals(zoomed, frame.zoom)
        assertEquals(listOf<ViewerGestureAction>(ViewerGestureAction.Settle), pipeline.release().actions)
    }

    @Test fun secondFingerTakesOverAPageDragAsAPinch() {
        val pipeline = testPipeline()
        pipeline.dragBy(-100f, 0f)
        val taken = pipeline.move(pinchSamples(400f, 600f))
        assertEquals(GestureLock.Pinch, pipeline.lock)
        assertTrue(taken.settle)
        assertEquals(0f, taken.edgeDragX, EPSILON)
        assertFalse(taken.dragging)
        val grown = pipeline.move(pinchSamples(300f, 700f))
        assertEquals(2f, grown.zoom.scale, EPSILON)
        val huge = pipeline.move(pinchSamples(0f, 1000f))
        assertEquals(4f, huge.zoom.scale, EPSILON)
        val release = pipeline.release()
        assertFalse(release.isTap)
        assertTrue(release.actions.isEmpty())
    }

    @Test fun fingerLeftAfterAPinchReAnchorsAndPansWithoutJump() {
        val pipeline = testPipeline()
        pipeline.move(pinchSamples(400f, 600f))
        pipeline.move(pinchSamples(300f, 700f))
        assertEquals(2f, pipeline.zoom.scale, EPSILON)
        pipeline.move(listOf(GestureSample(2L, GesturePoint(700f, 1000f))))
        assertEquals(GestureLock.Pan, pipeline.lock)
        // No jump to the finger's pinch-time position: the re-anchored frame only re-locks.
        assertEquals(ZoomPanState(2f, 0f, 0f), pipeline.zoom)
        pipeline.move(listOf(GestureSample(2L, GesturePoint(600f, 1000f))))
        assertEquals(ZoomPanState(2f, -100f, 0f), pipeline.zoom)
        assertFalse(pipeline.release().isTap)
    }
}

package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Direction locking of an image at rest (scale 1): page horizontally, pull down to dismiss. */
class ImageViewerGesturePipelineTest {
    @Test fun movementInsideTouchSlopIsSwallowed() {
        val pipeline = testPipeline()
        pipeline.start(1L, TestOrigin)
        pipeline.move(listOf(GestureSample(1L, GesturePoint(515f, 1000f))))
        val frame = pipeline.move(listOf(GestureSample(1L, GesturePoint(715f, 1000f))))
        assertEquals(GestureLock.Paging, pipeline.lock)
        assertEquals(200f, frame.edgeDragX, EPSILON)
        assertEquals(listOf<ViewerGestureAction>(ViewerGestureAction.Settle), pipeline.release().actions)
    }

    @Test fun horizontalDragBelowPagingDistanceSpringsBack() {
        val pipeline = testPipeline()
        val frame = pipeline.dragBy(-150f, 0f)
        assertEquals(GestureLock.Paging, pipeline.lock)
        assertTrue(frame.dragging)
        assertEquals(-150f, frame.edgeDragX, EPSILON)
        assertEquals(ZoomPanState(), frame.zoom)
        assertEquals(listOf<ViewerGestureAction>(ViewerGestureAction.Settle), pipeline.release().actions)
    }

    @Test fun horizontalDragPastPagingDistanceFlipsThePage() {
        val next = testPipeline()
        next.dragBy(-250f, 0f)
        assertEquals(
            listOf(ViewerGestureAction.Next, ViewerGestureAction.Settle),
            next.release().actions,
        )
        val previous = testPipeline()
        previous.dragBy(250f, 0f)
        assertEquals(
            listOf(ViewerGestureAction.Previous, ViewerGestureAction.Settle),
            previous.release().actions,
        )
    }

    @Test fun downwardPullDismissesOnlyPastItsThreshold() {
        val short = testPipeline()
        val frame = short.dragBy(0f, 200f)
        assertEquals(GestureLock.Dismiss, short.lock)
        assertEquals(200f, frame.pullY, EPSILON)
        assertEquals(listOf<ViewerGestureAction>(ViewerGestureAction.Settle), short.release().actions)
        val dismissed = testPipeline()
        dismissed.dragBy(0f, 400f)
        assertEquals(listOf<ViewerGestureAction>(ViewerGestureAction.Dismiss), dismissed.release().actions)
    }

    @Test fun upwardDragDoesNothingAtRest() {
        val pipeline = testPipeline()
        val frame = pipeline.dragBy(0f, -400f)
        val release = pipeline.release()
        assertEquals(GestureLock.Dismiss, pipeline.lock)
        assertEquals(0f, frame.pullY, EPSILON)
        assertEquals(ZoomPanState(), frame.zoom)
        assertTrue(release.actions.isEmpty())
        assertFalse(release.isTap)
    }

    @Test fun tinyMovementIsATap() {
        val pipeline = testPipeline()
        val frame = pipeline.dragBy(5f, 5f)
        val release = pipeline.release()
        assertEquals(GestureLock.None, pipeline.lock)
        assertEquals(ZoomPanState(), frame.zoom)
        assertTrue(release.isTap)
        assertTrue(release.actions.isEmpty())
        assertEquals(GesturePoint(505f, 1005f), release.position)
    }
}

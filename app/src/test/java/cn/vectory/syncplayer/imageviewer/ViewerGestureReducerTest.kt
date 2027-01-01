package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.GestureInput
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerGestureReducerTest {
    @Test fun returnKeepsReleaseFrameUntilAnimation() {
        val horizontal = ViewerGestureState(
            phase = ViewerPhase.Horizontal, transform = ViewerTransform(rawPageX = -30f),
        )
        val page = reduceViewerGesture(horizontal, GestureSignal.DragEnd(VelocityPx(0f, 0f)), reducerContext())
        assertEquals(listOf(ViewerAction.Return), page.actions)
        assertEquals(-30f, page.state.transform.rawPageX, 0f)
        val vertical = ViewerGestureState(phase = ViewerPhase.PullDismiss, transform = ViewerTransform(pullY = 30f))
        val pull = reduceViewerGesture(vertical, GestureSignal.DragEnd(VelocityPx(0f, 0f)), reducerContext())
        assertEquals(listOf(ViewerAction.Return), pull.actions)
        assertEquals(30f, pull.state.transform.pullY, 0f)
    }

    @Test fun samplingFrequencyDoesNotChangeHorizontalHandoff() {
        val single = ReducerHarness(ZoomPanState(2f))
        single.down(); single.move(-300f, 1000f)
        val many = ReducerHarness(ZoomPanState(2f))
        many.down()
        repeat(8) { many.move(400f - it * 100f, 1000f) }
        assertEquals(single.state.transform, many.state.transform)
    }

    @Test fun verticalNoiseNeverCreatesPageAndDoesNotBlockGlide() {
        val h = ReducerHarness(ZoomPanState(2f, -500f, 0f))
        h.down(); h.move(499f, 1100f); h.move(490f, 1200f)
        assertEquals(0f, h.state.transform.rawPageX, EPSILON)
        val velocity = VelocityPx(-10f, 900f)
        h.up(velocity)
        assertEquals(listOf(ViewerAction.Glide(velocity)), h.actions)
    }

    @Test fun upwardThenBackToOriginDoesNotDismiss() {
        val h = ReducerHarness()
        h.down(); h.move(500f, 500f); h.move(500f, 1000f); h.up()
        assertTrue(h.actions.isEmpty())
    }

    @Test fun flingDirectionAndBoundary() {
        val fling = VelocityPx(-900f, 0f)
        val fast = ReducerHarness(context = reducerContext(pageVelocity = fling))
        fast.down(); fast.move(450f, 1000f); fast.up(fling)
        assertEquals(listOf(ViewerAction.Turn(PageDirection.Next)), fast.actions)
        val reverse = ReducerHarness(context = reducerContext(pageVelocity = VelocityPx(900f, 0f)))
        reverse.down(); reverse.move(200f, 1000f); reverse.up()
        assertEquals(listOf(ViewerAction.Return), reverse.actions)
        val boundary = ReducerHarness(context = reducerContext(availability = PageAvailability(true, false)))
        boundary.down(); boundary.move(200f, 1000f); boundary.up()
        assertEquals(listOf(ViewerAction.Boundary(PageDirection.Next), ViewerAction.Return), boundary.actions)
    }

    @Test fun pinchPairChangesAndRemainingFingerCannotNavigate() {
        val h = ReducerHarness()
        h.down()
        h.pointers(sample(1, 400f, 1000f), sample(2, 600f, 1000f))
        h.pointers(sample(1, 300f, 1000f), sample(2, 700f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(0, 0f, 1000f), sample(1, 300f, 1000f), sample(2, 700f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(1, 300f, 1000f), sample(2, 700f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(2, 700f, 1000f))
        assertFalse(h.state.navigationAllowed)
        h.move(-500f, 1000f)
        assertEquals(0f, h.state.transform.rawPageX, EPSILON)
        h.up()
        assertTrue(h.state.navigationAllowed)
        assertFalse(h.actions.any { it is ViewerAction.Turn || it is ViewerAction.Dismiss })
    }

    @Test fun higherIdThirdFingerResetsPinchBaseline() {
        val h = ReducerHarness()
        h.down()
        h.pointers(sample(1, 400f, 1000f), sample(2, 600f, 1000f))
        h.pointers(sample(1, 300f, 1000f), sample(2, 700f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(1, 200f, 1000f), sample(2, 800f, 1000f), sample(3, 900f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(1, 100f, 1000f), sample(2, 900f, 1000f))
        assertEquals(2f, h.state.transform.zoom.scale, EPSILON)
        h.pointers(sample(1, 100f, 1000f))
        assertFalse(h.state.navigationAllowed)
        h.up()
        assertTrue(h.state.navigationAllowed)
    }

    @Test fun remainingFingerCannotDismissAtRest() {
        val h = ReducerHarness()
        h.down(); h.pointers(sample(1, 400f, 1000f), sample(2, 600f, 1000f))
        h.pointers(sample(1, 400f, 1000f)); h.move(400f, 1600f); h.up()
        assertFalse(h.actions.contains(ViewerAction.Dismiss))
    }

    @Test fun allUpAndCancelSnapNearRest() {
        val initial = ViewerGestureState(transform = ViewerTransform(zoom = ZoomPanState(1.02f, 3f, 4f)))
        val allUp = reduceViewerGesture(initial, GestureSignal.AllUp, reducerContext())
        assertEquals(ZoomPanState(), allUp.state.transform.zoom)
        val cancelled = reduceViewerGesture(initial, GestureSignal.Cancelled(CancelReason.Platform), reducerContext())
        assertEquals(ZoomPanState(), cancelled.state.transform.zoom)
        assertTrue(cancelled.actions.isEmpty())
    }

    @Test fun notReadyDoesNotZoomButCanPage() {
        val h = ReducerHarness(context = reducerContext(ready = false))
        h.down(); h.pointers(sample(1, 400f, 1000f), sample(2, 600f, 1000f))
        h.pointers(sample(1, 300f, 1000f), sample(2, 700f, 1000f))
        assertEquals(ZoomPanState(), h.state.transform.zoom)
        h.pointers(); h.down(); h.move(200f, 1000f); h.up()
        assertEquals(listOf(ViewerAction.Turn(PageDirection.Next)), h.actions)
    }

    @Test fun cancelClearsFeedbackWithoutCommitting() {
        val h = ReducerHarness()
        h.down(); h.move(200f, 1000f)
        h.feed(GestureInput.Cancel(CancelReason.Platform))
        assertEquals(listOf(ViewerAction.Return), h.actions)
        assertEquals(ViewerTransform(), h.state.transform)
        assertEquals(ViewerPhase.Idle, h.state.phase)
    }

    @Test fun tapsRespectSuppressionAndReadiness() {
        val point = PointPx(10f, 20f)
        val suppressed = ViewerGestureState(suppressTap = true)
        assertTrue(reduceViewerGesture(suppressed, GestureSignal.SingleTap(point), reducerContext()).actions.isEmpty())
        assertTrue(reduceViewerGesture(suppressed, GestureSignal.DoubleTap(point), reducerContext()).actions.isEmpty())
        val notReady = reduceViewerGesture(ViewerGestureState(), GestureSignal.DoubleTap(point), reducerContext(false))
        assertTrue(notReady.actions.isEmpty())
        assertEquals(
            listOf(ViewerAction.DoubleTap(GesturePoint(10f, 20f))),
            reduceViewerGesture(ViewerGestureState(), GestureSignal.DoubleTap(point), reducerContext()).actions,
        )
    }
}

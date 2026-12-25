package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureGeometryTest {
    private val geometry = testGeometry()
    private val rest = ZoomPanState()

    @Test fun fitContentSizeLetterboxesWideImageAndFallsBackToViewport() {
        val fitted = fitContentSize(TestViewport, GestureSize(4000f, 2000f))
        assertEquals(1000f, fitted.width, EPSILON)
        assertEquals(500f, fitted.height, EPSILON)
        assertEquals(TestViewport, fitContentSize(TestViewport, null))
        assertEquals(TestViewport, fitContentSize(TestViewport, GestureSize(0f, 2000f)))
    }

    @Test fun boundsFollowScaleAndNeverGoNegativeAtRest() {
        assertEquals(PanBounds(500f, 1000f), geometry.bounds(2f))
        assertEquals(PanBounds(0f, 0f), geometry.bounds(1f))
    }

    @Test fun clampKeepsPanInsideBounds() {
        assertEquals(ZoomPanState(2f, 500f, -1000f), geometry.clamp(ZoomPanState(2f, 900f, -4000f)))
    }

    @Test fun horizontalPanIsOnlyPossibleWhileContentRemainsInThatDirection() {
        val zoomed = ZoomPanState(scale = 2f)
        assertFalse(geometry.canPanHorizontally(rest, 25f))
        assertFalse(geometry.canPanHorizontally(rest, -25f))
        assertTrue(geometry.canPanHorizontally(zoomed, 25f))
        assertTrue(geometry.canPanHorizontally(zoomed, -25f))
        val rightEdge = zoomed.copy(offsetX = -500f)
        assertFalse(geometry.canPanHorizontally(rightEdge, -25f))
        assertTrue(geometry.canPanHorizontally(rightEdge, 25f))
        val leftEdge = zoomed.copy(offsetX = 500f)
        assertFalse(geometry.canPanHorizontally(leftEdge, 25f))
        assertTrue(geometry.canPanHorizontally(leftEdge, -25f))
    }

    @Test fun wideImageOnlyPansHorizontallyUntilFullyZoomed() {
        val wide = testGeometry(GestureSize(1000f, 500f))
        assertEquals(PanBounds(750f, 0f), wide.bounds(2.5f))
        assertEquals(2000f, wide.bounds(5f).maxX, EPSILON)
        assertEquals(250f, wide.bounds(5f).maxY, EPSILON)
    }

    @Test fun doubleTapZoomsAroundTheTappedPointAndBackToRest() {
        val zoomedIn = geometry.doubleTapTarget(rest, GesturePoint(300f, 800f))
        assertEquals(ZoomPanState(2.5f, 300f, 300f), zoomedIn)
        assertEquals(rest, geometry.doubleTapTarget(zoomedIn, GesturePoint(300f, 800f)))
    }

    @Test fun anchoredZoomIsClampedToScaleAndContentBounds() {
        val wide = GestureGeometry.of(TestViewport, GestureSize(4000f, 2000f))
        assertEquals(ZoomPanState(2.5f, 0f, 0f), wide.anchoredZoom(rest, GesturePoint(500f, 0f), 2.5f))
        assertEquals(5f, geometry.anchoredZoom(zoomed(), TestOrigin, 10f).scale, EPSILON)
    }

    @Test fun pinchKeepsTheMidpointStillAndLimitsEachFrameRatio() {
        val first = geometry.pinch(rest, p(400f, 600f), p(600f, 600f), p(300f, 600f), p(700f, 600f))
        assertEquals(ZoomPanState(2f, 0f, 400f), first)
        val second = geometry.pinch(first, p(300f, 600f), p(700f, 600f), p(-2000f, 600f), p(3000f, 600f))
        assertEquals(4f, second.scale, EPSILON)
        assertEquals(rest, geometry.pinch(rest, p(500f, 500f), p(500f, 500f), p(400f, 500f), p(600f, 500f)))
    }

    @Test fun pinchFollowsTheMidpointShiftAtConstantSpan() {
        val shifted = geometry.pinch(
            zoomed(),
            p(350f, 1100f),
            p(650f, 1100f),
            p(400f, 1200f),
            p(700f, 1200f),
        )
        assertEquals(ZoomPanState(2f, 50f, 100f), shifted)
    }

    @Test fun dismissThresholdAndDoubleTapDistance() {
        assertEquals(400f, dismissDistance(2000f, 300f), EPSILON)
        assertEquals(300f, dismissDistance(1000f, 300f), EPSILON)
        assertTrue(isDoubleTap(GesturePoint(0f, 0f), GesturePoint(3f, 4f), 5f))
        assertFalse(isDoubleTap(GesturePoint(0f, 0f), GesturePoint(3f, 4f), 4f))
    }

    private fun p(x: Float, y: Float) = GesturePoint(x, y)

    private fun zoomed() = ZoomPanState(scale = 2f)
}

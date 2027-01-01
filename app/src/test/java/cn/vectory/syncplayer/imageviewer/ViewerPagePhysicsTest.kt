package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerPagePhysicsTest {
    private val thresholds = PageThresholds(
        distancePx = 60f,
        minimumFlingDistancePx = 16f,
        minimumFlingVelocityPx = 600f,
    )
    private val bothAvailable = PageAvailability(previous = true, next = true)
    private val noVelocity = VelocityPx(0f, 0f)

    @Test fun distributeHorizontalPansContentInsideBounds() {
        val result = distributeHorizontal(contentX = 100f, rawPageX = 0f, deltaX = -40f, boundX = 500f)
        assertEquals(HorizontalResult(contentX = 60f, rawPageX = 0f), result)
    }

    @Test fun distributeHorizontalKeepsOverscrollRemainderAcrossEdgeInSameFrame() {
        val crossesRight = distributeHorizontal(contentX = 450f, rawPageX = 0f, deltaX = 100f, boundX = 500f)
        assertEquals(HorizontalResult(contentX = 500f, rawPageX = 50f), crossesRight)
        val crossesLeft = distributeHorizontal(contentX = -450f, rawPageX = 0f, deltaX = -100f, boundX = 500f)
        assertEquals(HorizontalResult(contentX = -500f, rawPageX = -50f), crossesLeft)
    }

    @Test fun distributeHorizontalConsumesRawOverscrollBeforePanningContent() {
        val reversal = distributeHorizontal(contentX = 500f, rawPageX = 30f, deltaX = -40f, boundX = 500f)
        assertEquals(HorizontalResult(contentX = 490f, rawPageX = 0f), reversal)
        val stillOverscrolled = distributeHorizontal(contentX = 500f, rawPageX = 30f, deltaX = -10f, boundX = 500f)
        assertEquals(HorizontalResult(contentX = 500f, rawPageX = 20f), stillOverscrolled)
    }

    @Test fun distributeHorizontalTreatsDegenerateBoundAsZero() {
        val zeroBound = distributeHorizontal(contentX = 10f, rawPageX = -20f, deltaX = 80f, boundX = 0f)
        assertEquals(HorizontalResult(contentX = 0f, rawPageX = 70f), zeroBound)
        val negativeBound = distributeHorizontal(contentX = 0f, rawPageX = 0f, deltaX = -25f, boundX = -100f)
        assertEquals(HorizontalResult(contentX = 0f, rawPageX = -25f), negativeBound)
        val nonFiniteBound = distributeHorizontal(contentX = 0f, rawPageX = 0f, deltaX = 12f, boundX = Float.NaN)
        assertEquals(HorizontalResult(contentX = 0f, rawPageX = 12f), nonFiniteBound)
    }

    @Test fun resolvePageReleaseReturnsNoneForZeroOrNonFinitePage() {
        val pages = listOf(0f, -0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (pageX in pages) {
            val decision = resolvePageRelease(pageX, noVelocity, bothAvailable, thresholds)
            assertEquals(PageReleaseDecision.None, decision)
        }
    }

    @Test fun resolvePageReleaseTurnsAtExactDistanceThresholdEitherDirection() {
        val previous = resolvePageRelease(60f, noVelocity, bothAvailable, thresholds)
        val next = resolvePageRelease(-60f, noVelocity, bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), previous)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Next), next)
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(59.9f, noVelocity, bothAvailable, thresholds))
    }

    @Test fun resolvePageReleaseAcceptsFlingAtExactVelocityAndDistanceThresholds() {
        val forward = resolvePageRelease(16f, VelocityPx(600f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), forward)
        val backward = resolvePageRelease(-16f, VelocityPx(-600f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Next), backward)
        val horizontalEdge = resolvePageRelease(20f, VelocityPx(600f, 480f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), horizontalEdge)
        val verticalDominated = resolvePageRelease(20f, VelocityPx(600f, 481f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Return, verticalDominated)
        val tooShort = resolvePageRelease(15.9f, VelocityPx(2000f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Return, tooShort)
        val tooSlow = resolvePageRelease(20f, VelocityPx(599.9f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Return, tooSlow)
    }

    @Test fun resolvePageReleaseCancelsFastReverseFling() {
        val cancelPrevious = resolvePageRelease(100f, VelocityPx(-600f, 0f), bothAvailable, thresholds)
        val cancelNext = resolvePageRelease(-100f, VelocityPx(600f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Return, cancelPrevious)
        assertEquals(PageReleaseDecision.Return, cancelNext)
        val slowReverse = resolvePageRelease(100f, VelocityPx(-599f, 0f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), slowReverse)
        val verticalReverse = resolvePageRelease(100f, VelocityPx(-600f, 1000f), bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), verticalReverse)
    }

    @Test fun resolvePageReleaseDistinguishesBoundaryFromReturn() {
        val onlyNext = PageAvailability(previous = false, next = true)
        val onlyPrevious = PageAvailability(previous = true, next = false)
        val unavailable = PageAvailability(previous = false, next = false)
        val boundaryPrevious = resolvePageRelease(60f, noVelocity, onlyNext, thresholds)
        val boundaryNext = resolvePageRelease(-60f, noVelocity, onlyPrevious, thresholds)
        val flingBoundary = resolvePageRelease(20f, VelocityPx(700f, 0f), onlyNext, thresholds)
        assertEquals(PageReleaseDecision.Boundary(PageDirection.Previous), boundaryPrevious)
        assertEquals(PageReleaseDecision.Boundary(PageDirection.Next), boundaryNext)
        assertEquals(PageReleaseDecision.Boundary(PageDirection.Previous), flingBoundary)
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(20f, noVelocity, onlyNext, thresholds))
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(-20f, noVelocity, onlyPrevious, thresholds))
        val noTargetTurned = resolvePageRelease(-60f, noVelocity, unavailable, thresholds)
        assertEquals(PageReleaseDecision.Boundary(PageDirection.Next), noTargetTurned)
    }

    @Test fun resolvePageReleaseDefendsAgainstNonFiniteVelocity() {
        val nanVelocity = VelocityPx(Float.NaN, 0f)
        val infiniteVx = VelocityPx(Float.POSITIVE_INFINITY, 0f)
        val infiniteVy = VelocityPx(2000f, Float.POSITIVE_INFINITY)
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(20f, nanVelocity, bothAvailable, thresholds))
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(20f, infiniteVx, bothAvailable, thresholds))
        assertEquals(PageReleaseDecision.Return, resolvePageRelease(20f, infiniteVy, bothAvailable, thresholds))
        val nanByDistance = resolvePageRelease(60f, nanVelocity, bothAvailable, thresholds)
        val infiniteByDistance = resolvePageRelease(60f, infiniteVx, bothAvailable, thresholds)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), nanByDistance)
        assertEquals(PageReleaseDecision.Turn(PageDirection.Previous), infiniteByDistance)
    }

    @Test fun resistedDistanceIsZeroForInvalidOrZeroInput() {
        assertEquals(0f, resistedDistance(0f, 100f), EPSILON)
        assertEquals(0f, resistedDistance(-0f, 100f), EPSILON)
        assertEquals(0f, resistedDistance(50f, 0f), EPSILON)
        assertEquals(0f, resistedDistance(50f, -10f), EPSILON)
        assertEquals(0f, resistedDistance(50f, Float.NaN), EPSILON)
        assertEquals(0f, resistedDistance(50f, Float.POSITIVE_INFINITY), EPSILON)
        assertEquals(0f, resistedDistance(Float.NaN, 100f), EPSILON)
        assertEquals(0f, resistedDistance(Float.POSITIVE_INFINITY, 100f), EPSILON)
    }

    @Test fun resistedDistanceIsMonotonicAndBoundedByLimit() {
        val limit = 120f
        var previous = 0f
        for (raw in listOf(1f, 10f, 40f, 100f, 300f, 1000f)) {
            val current = resistedDistance(raw, limit)
            assertTrue(current > previous)
            assertTrue(current < limit)
            previous = current
        }
    }

    @Test fun resistedDistanceIsOddSymmetricAndNeverExceedsRaw() {
        val limit = 100f
        for (raw in listOf(5f, 25f, 80f, 400f)) {
            val forward = resistedDistance(raw, limit)
            val backward = resistedDistance(-raw, limit)
            assertEquals(-forward, backward, EPSILON)
            assertTrue(forward > 0f)
            assertTrue(forward <= raw)
        }
        val small = resistedDistance(1f, limit)
        assertTrue(small > 0f)
        assertTrue(small < 1f)
    }

    @Test fun boundaryResistanceLimitFollowsWidthAndDensityCaps() {
        assertEquals(144f, boundaryResistanceLimit(2000f, 2f), EPSILON)
        assertEquals(36f, boundaryResistanceLimit(200f, 2f), EPSILON)
        assertEquals(0f, boundaryResistanceLimit(0f, 2f), EPSILON)
        assertEquals(0f, boundaryResistanceLimit(1000f, -1f), EPSILON)
        assertEquals(0f, boundaryResistanceLimit(Float.NaN, 2f), EPSILON)
        assertEquals(0f, boundaryResistanceLimit(1000f, Float.POSITIVE_INFINITY), EPSILON)
    }

    @Test fun pageThresholdsFollowsDistanceFlingAndVelocityCaps() {
        val large = pageThresholds(widthPx = 1080f, density = 3f, touchSlopPx = 24f, minimumFlingPx = 200f)
        assertEquals(PageThresholds(180f, 48f, 1800f, 1.25f), large)
        val small = pageThresholds(widthPx = 200f, density = 3f, touchSlopPx = 24f, minimumFlingPx = 200f)
        assertEquals(PageThresholds(50f, 48f, 1800f, 1.25f), small)
    }

    @Test fun pageThresholdsUsesTouchSlopAndMinimumFlingOverrides() {
        val slop = pageThresholds(widthPx = 1000f, density = 2f, touchSlopPx = 40f, minimumFlingPx = 200f)
        assertEquals(PageThresholds(120f, 40f, 1200f), slop)
        val fling = pageThresholds(widthPx = 1000f, density = 1f, touchSlopPx = 8f, minimumFlingPx = 1000f)
        assertEquals(PageThresholds(60f, 16f, 1000f), fling)
        val short = pageThresholds(widthPx = 80f, density = 3f, touchSlopPx = 24f, minimumFlingPx = 100f)
        assertEquals(PageThresholds(20f, 20f, 1800f), short)
    }

    @Test fun pageThresholdsDefendsAgainstDegenerateWidthOrDensity() {
        val zeroWidth = pageThresholds(0f, 3f, 24f, 200f)
        assertEquals(0f, zeroWidth.distancePx, EPSILON)
        assertEquals(0f, zeroWidth.minimumFlingDistancePx, EPSILON)
        assertEquals(1800f, zeroWidth.minimumFlingVelocityPx, EPSILON)
        val badWidths = listOf(-100f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (width in badWidths) {
            val result = pageThresholds(width, 2f, 16f, 100f)
            assertTrue(result.distancePx.isFinite())
            assertEquals(0f, result.distancePx, EPSILON)
            assertEquals(0f, result.minimumFlingDistancePx, EPSILON)
            assertEquals(1200f, result.minimumFlingVelocityPx, EPSILON)
        }
        val badDensities = listOf(0f, -2f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (density in badDensities) {
            val result = pageThresholds(1000f, density, 16f, 100f)
            assertTrue(result.distancePx.isFinite())
            assertEquals(0f, result.distancePx, EPSILON)
            assertEquals(0f, result.minimumFlingDistancePx, EPSILON)
            assertEquals(100f, result.minimumFlingVelocityPx, EPSILON)
        }
        val badAux = pageThresholds(1000f, 2f, Float.NaN, Float.NaN)
        assertTrue(badAux.minimumFlingDistancePx.isFinite())
        assertTrue(badAux.minimumFlingVelocityPx.isFinite())
        assertEquals(32f, badAux.minimumFlingDistancePx, EPSILON)
        assertEquals(1200f, badAux.minimumFlingVelocityPx, EPSILON)
    }
}

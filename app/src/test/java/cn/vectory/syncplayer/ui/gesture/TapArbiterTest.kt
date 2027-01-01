package cn.vectory.syncplayer.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapArbiterTest {
    private val point = PointPx(0f, 0f)
    private fun arbiter() = TapArbiter(GesturePolicy(10f, 30f, 40, 300, 500))

    @Test fun distantAndEarlyDownCommitFirstTap() {
        listOf(PointPx(31f, 0f) to 100L, point to 20L, point to 400L).forEach { (next, time) ->
            val taps = arbiter()
            taps.down(point, 0)
            taps.up(point, 10)
            assertEquals(listOf(GestureSignal.SingleTap(point)), taps.down(next, time))
        }
    }

    @Test fun doubleTapCommitsOnUpAndOldTimeoutIsIgnored() {
        val taps = arbiter()
        taps.down(point, 0)
        taps.up(point, 10)
        val old = taps.deadline!!
        assertTrue(taps.down(point, 60).isEmpty())
        assertTrue(taps.timeout(old.token, old.atMs, point).isEmpty())
        assertEquals(listOf(GestureSignal.DoubleTap(point)), taps.up(point, 80))
    }

    @Test fun doubleTapUsesFirstDownCoordinates() {
        val taps = arbiter()
        val first = PointPx(10f, 5f)
        taps.down(first, 0)
        taps.up(PointPx(12f, 5f), 10)
        taps.down(PointPx(20f, 5f), 60)
        assertEquals(listOf(GestureSignal.DoubleTap(first)), taps.up(PointPx(22f, 5f), 80))
    }

    @Test fun timeoutAndHoldHaveIndependentTokens() {
        val taps = arbiter()
        taps.down(point, 0)
        val hold = taps.deadline!!
        assertTrue(taps.timeout(hold.token, hold.atMs - 1, point).isEmpty())
        assertEquals(listOf(GestureSignal.HoldStart(point)), taps.timeout(hold.token, hold.atMs, point))
        assertEquals(listOf(GestureSignal.HoldEnd), taps.up(point, 600))
        taps.down(point, 700)
        taps.up(point, 710)
        val single = taps.deadline!!
        assertTrue(single.token > hold.token)
        assertEquals(listOf(GestureSignal.SingleTap(point)), taps.timeout(single.token, single.atMs, point))
    }

    @Test fun lateHoldDeadlineBeatsDoubleTapUp() {
        val taps = arbiter()
        taps.down(point, 0)
        taps.up(point, 10)
        taps.down(point, 60)
        val hold = taps.deadline!!
        val signals = taps.up(point, hold.atMs + 1)
        assertEquals(listOf(GestureSignal.HoldStart(point), GestureSignal.HoldEnd), signals)
        assertTrue(taps.timeout(hold.token, hold.atMs + 2, point).isEmpty())
    }

    @Test fun exactDoubleTapDeadlineIsOrderIndependent() {
        val downFirst = arbiter()
        downFirst.down(point, 0)
        downFirst.up(point, 10)
        val deadline = downFirst.deadline!!
        val downFirstSignals = downFirst.down(point, deadline.atMs)
        val downFirstTimeout = downFirst.timeout(deadline.token, deadline.atMs, point)

        val timeoutFirst = arbiter()
        timeoutFirst.down(point, 0)
        timeoutFirst.up(point, 10)
        val timeoutSignals = timeoutFirst.timeout(timeoutFirst.deadline!!.token, deadline.atMs, point)
        val timeoutDown = timeoutFirst.down(point, deadline.atMs)

        assertEquals(listOf(GestureSignal.SingleTap(point)), downFirstSignals)
        assertTrue(downFirstTimeout.isEmpty())
        assertEquals(listOf(GestureSignal.SingleTap(point)), timeoutSignals)
        assertTrue(timeoutDown.isEmpty())
    }
}

package cn.vectory.syncplayer.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureKernelTest {
    private val policy = GesturePolicy(10f, 30f, 40, 300, 500)
    private fun pointer(id: Long, x: Float, y: Float = 0f) = PointerSample(id, PointPx(x, y))
    private val zero = VelocityPx(0f, 0f)

    @Test fun dragUsesCumulativeDistanceAndFinalPoint() {
        fun start(samples: List<Float>): GestureSignal.DragStart {
            val kernel = GestureKernel(policy)
            kernel.accept(GestureInput.Down(pointer(1, 0f), 0))
            return samples.flatMap { kernel.accept(GestureInput.Move(listOf(pointer(1, it)), 1)).signals }
                .filterIsInstance<GestureSignal.DragStart>().single()
        }
        assertEquals(start(listOf(20f)).initialDelta, start(listOf(4f, 8f, 20f)).initialDelta)
        val kernel = GestureKernel(policy)
        kernel.accept(GestureInput.Down(pointer(1, 0f), 0))
        kernel.accept(GestureInput.Move(listOf(pointer(1, 20f)), 1))
        val result = kernel.accept(GestureInput.Up(pointer(1, 25f), 2, zero)).signals
        val expected = listOf(
            GestureSignal.Drag(PointPx(25f, 0f), PointPx(5f, 0f)),
            GestureSignal.DragEnd(zero), GestureSignal.AllUp,
        )
        assertEquals(expected, result)
    }

    @Test fun multiReanchorsAndUsesNewOrigin() {
        val kernel = GestureKernel(policy)
        val a = pointer(1, 0f)
        val b = pointer(2, 100f)
        val c = pointer(3, 200f)
        kernel.accept(GestureInput.Down(a, 0))
        listOf(listOf(a, b), listOf(a, b, c), listOf(b, c)).forEach {
            assertEquals(listOf(GestureSignal.Multi(it)), kernel.accept(GestureInput.PointerSetChanged(it, 1)).signals)
        }
        val reanchor = kernel.accept(GestureInput.PointerSetChanged(listOf(b), 2))
        assertEquals(listOf(GestureSignal.Reanchor(b)), reanchor.signals)
        val move = kernel.accept(GestureInput.Move(listOf(pointer(2, 120f)), 3))
        val start = move.signals.single() as GestureSignal.DragStart
        assertEquals(b.point, start.origin)
        assertEquals(listOf(GestureSignal.AllUp), kernel.accept(GestureInput.PointerSetChanged(emptyList(), 4)).signals)
    }

    @Test fun cancelNeverCommitsAndInvalidatesTimers() {
        val kernel = GestureKernel(policy)
        val deadline = kernel.accept(GestureInput.Down(pointer(1, 0f), 0)).deadlines.single()
        val cancelled = kernel.reset(CancelReason.Platform)
        assertEquals(listOf(GestureSignal.Cancelled(CancelReason.Platform)), cancelled.signals)
        assertTrue(kernel.accept(GestureInput.Timeout(deadline.token, deadline.atMs)).signals.isEmpty())
    }

    @Test fun diagonalObservationPermanentlyCancelsTap() {
        val kernel = GestureKernel(policy)
        kernel.accept(GestureInput.Down(pointer(1, 0f), 0))
        assertTrue(kernel.accept(GestureInput.Move(listOf(pointer(1, 8f, 8f)), 1)).signals.isEmpty())
        val up = kernel.accept(GestureInput.Up(pointer(1, 0f), 2, zero))
        assertEquals(listOf(GestureSignal.AllUp), up.signals)
        assertTrue(up.deadlines.isEmpty())
    }

    @Test fun secondTapDragDiscardsFirstTap() {
        val kernel = GestureKernel(policy)
        kernel.accept(GestureInput.Down(pointer(1, 0f), 0))
        val old = kernel.accept(GestureInput.Up(pointer(1, 0f), 10, zero)).deadlines.single()
        kernel.accept(GestureInput.Down(pointer(1, 0f), 60))
        kernel.accept(GestureInput.Move(listOf(pointer(1, 20f)), 70))
        val up = kernel.accept(GestureInput.Up(pointer(1, 20f), 80, zero))
        assertFalse(up.signals.any { it is GestureSignal.SingleTap || it is GestureSignal.DoubleTap })
        assertTrue(kernel.accept(GestureInput.Timeout(old.token, old.atMs)).signals.isEmpty())
    }

    @Test fun lateHoldTimeoutDoesNotAllowDoubleTapCommit() {
        val kernel = GestureKernel(policy)
        kernel.accept(GestureInput.Down(pointer(1, 0f), 0))
        kernel.accept(GestureInput.Up(pointer(1, 0f), 10, zero))
        val hold = kernel.accept(GestureInput.Down(pointer(1, 0f), 60)).deadlines.single()
        val up = kernel.accept(GestureInput.Up(pointer(1, 0f), hold.atMs + 1, zero))
        assertEquals(
            listOf(GestureSignal.HoldStart(PointPx(0f, 0f)), GestureSignal.HoldEnd, GestureSignal.AllUp),
            up.signals,
        )
        assertTrue(kernel.accept(GestureInput.Timeout(hold.token, hold.atMs + 2)).signals.isEmpty())
    }
}

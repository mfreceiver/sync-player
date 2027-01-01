package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerSlotLayoutTest {
    private val both = PageAvailability(previous = true, next = true)

    @Test fun followsAvailablePagesAndClampsAtViewportWidth() {
        for (raw in listOf(-250f, -35f, 0f, 35f, 250f)) {
            val offsets = computeSlotOffsets(raw, 100f, both, 18f)
            assertEquals(raw.coerceIn(-100f, 100f), offsets.visiblePageX, 0f)
            assertEquals(100f, offsets.currentX - offsets.previousX, 0f)
            assertEquals(100f, offsets.nextX - offsets.currentX, 0f)
            assertEquals(offsets.visiblePageX, offsets.currentX, 0f)
        }
    }

    @Test fun resistsAtEitherBoundary() {
        val first = computeSlotOffsets(50f, 100f, PageAvailability(false, true), 18f)
        val last = computeSlotOffsets(-50f, 100f, PageAvailability(true, false), 18f)
        assertEquals(resistedDistance(50f, 18f), first.visiblePageX, 0f)
        assertEquals(resistedDistance(-50f, 18f), last.visiblePageX, 0f)
        assertTrue(first.visiblePageX > 0f && first.visiblePageX < 18f)
        assertTrue(last.visiblePageX < 0f && last.visiblePageX > -18f)
    }

    @Test fun zeroWidthIsSafe() {
        assertEquals(SlotOffsets(0f, 0f, 0f, 0f), computeSlotOffsets(20f, 0f, both, 18f))
    }
}

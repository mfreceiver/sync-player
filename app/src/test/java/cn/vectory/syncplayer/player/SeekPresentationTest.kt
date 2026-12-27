package cn.vectory.syncplayer.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SeekPresentationTest {
    @Test fun `time and track use the drag target until release for either input`() {
        SeekInput.entries.forEach { input ->
            val drag = SeekPresentation(phase = SeekPhase.Dragging, input = input, targetMs = 20_000L)
            assertEquals(20_000L, drag.displayPosition(500L, 60_000L))
            assertEquals(0L, drag.displayPosition(500L, 0L))
            assertEquals(500L, drag.copy(phase = SeekPhase.Idle).displayPosition(500L, 60_000L))
        }
    }

    @Test fun `generic segment math applies the supplied scale`() {
        // Utility arithmetic only; live player input always supplies Full (1f).
        val first = resolveSegmentTargetMs(10f, 30f, 100, 10_000L, 5_000L, 1f)
        val second = resolveSegmentTargetMs(30f, 50f, 100, 10_000L, first, 0.25f)
        assertEquals(7_000L, first)
        assertEquals(7_500L, second)
    }

    @Test fun `absolute rail stays clamped through excursions beyond both edges`() {
        val resolver = TrackSeekResolver(20f, 200L, 100, 1_000L)
        assertEquals(1_000L, resolver.move(110f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(1_000L, resolver.move(105f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(950L, resolver.move(95f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(0L, resolver.move(-10f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(0L, resolver.move(-5f, SeekPrecision.Full, relativeRequested = false))
    }

    @Test fun `legacy fine requests cannot change absolute track semantics`() {
        val resolver = TrackSeekResolver(20f, 200L, 100, 1_000L)
        assertEquals(400L, resolver.move(40f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(500L, resolver.move(50f, SeekPrecision.Quarter, relativeRequested = true))
        assertEquals(600L, resolver.move(60f, SeekPrecision.Quarter, relativeRequested = true))
        assertEquals(700L, resolver.move(70f, SeekPrecision.Full, relativeRequested = false))
        assertEquals(800L, resolver.move(80f, SeekPrecision.Full, relativeRequested = false))
    }
}

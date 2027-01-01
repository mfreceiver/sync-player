package cn.vectory.syncplayer.playback.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRequestGateTest {

    private val gate = MediaRequestGate()

    @Test
    fun `initial state has no current key`() {
        assertNull(gate.current)
        assertFalse(gate.isCurrent(MediaRequestKey(mediaId = 1L, generation = 0L)))
    }

    @Test
    fun `switching A to B then back to A supersedes older keys`() {
        val firstA = gate.begin(1L)
        val b = gate.begin(2L)
        val secondA = gate.begin(1L)

        assertNotEquals(firstA.generation, secondA.generation)
        assertTrue(gate.isCurrent(secondA))
        assertFalse(gate.isCurrent(firstA))
        assertFalse(gate.isCurrent(b))
        assertEquals(secondA, gate.current)
    }

    @Test
    fun `retrying the same media id still advances generation`() {
        val first = gate.begin(7L)
        val second = gate.begin(7L)

        assertEquals(7L, second.mediaId)
        assertEquals(first.generation + 1L, second.generation)
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
    }

    @Test
    fun `invalidate clears current and keeps generation monotonic`() {
        val before = gate.begin(3L)
        val latest = gate.begin(3L)

        gate.invalidate()

        assertNull(gate.current)
        assertFalse(gate.isCurrent(latest))

        val after = gate.begin(3L)
        assertEquals(before.generation + 2L, after.generation)
        assertNotEquals(latest.generation, after.generation)
        assertTrue(gate.isCurrent(after))
    }

    @Test
    fun `invalidate is safe when no request is active`() {
        gate.invalidate()
        assertNull(gate.current)

        val key = gate.begin(5L)
        assertEquals(1L, key.generation)
        assertTrue(gate.isCurrent(key))
    }
}

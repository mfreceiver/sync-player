package cn.vectory.syncplayer.playback.queue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaQueueSnapshotTest {

    @Test
    fun `empty snapshot has zero revision and no neighbours`() {
        val snapshot = MediaQueueSnapshot.empty()

        assertEquals(0L, snapshot.revision)
        assertEquals(emptyList<Long>(), snapshot.ids)
        assertEquals(QueueNeighbors(5L, -1, null, null), snapshot.neighbors(5L))
        assertNull(snapshot.adjacent(5L, QueueDirection.Previous))
        assertNull(snapshot.adjacent(5L, QueueDirection.Next))
        assertFalse(snapshot.isAdjacent(5L, 6L, QueueDirection.Next))
    }

    @Test
    fun `single item has no neighbours`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(7L))

        assertEquals(QueueNeighbors(7L, 0, null, null), snapshot.neighbors(7L))
        assertNull(snapshot.adjacent(7L, QueueDirection.Previous))
        assertNull(snapshot.adjacent(7L, QueueDirection.Next))
    }

    @Test
    fun `neighbours cover first middle and last items`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(10L, 20L, 30L))

        assertEquals(QueueNeighbors(10L, 0, null, 20L), snapshot.neighbors(10L))
        assertEquals(QueueNeighbors(20L, 1, 10L, 30L), snapshot.neighbors(20L))
        assertEquals(QueueNeighbors(30L, 2, 20L, null), snapshot.neighbors(30L))

        assertEquals(20L, snapshot.adjacent(10L, QueueDirection.Next))
        assertNull(snapshot.adjacent(10L, QueueDirection.Previous))
        assertEquals(10L, snapshot.adjacent(20L, QueueDirection.Previous))
        assertEquals(30L, snapshot.adjacent(20L, QueueDirection.Next))
        assertEquals(20L, snapshot.adjacent(30L, QueueDirection.Previous))
        assertNull(snapshot.adjacent(30L, QueueDirection.Next))
    }

    @Test
    fun `isAdjacent checks only the requested direction`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(10L, 20L, 30L))

        assertTrue(snapshot.isAdjacent(10L, 20L, QueueDirection.Next))
        assertFalse(snapshot.isAdjacent(10L, 20L, QueueDirection.Previous))
        assertTrue(snapshot.isAdjacent(20L, 10L, QueueDirection.Previous))
        assertFalse(snapshot.isAdjacent(20L, 30L, QueueDirection.Previous))
        assertFalse(snapshot.isAdjacent(10L, 30L, QueueDirection.Next))
        assertFalse(snapshot.isAdjacent(99L, 20L, QueueDirection.Next))
    }

    @Test
    fun `unknown id resolves to sentinel neighbours`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(10L, 20L))

        assertEquals(QueueNeighbors(99L, -1, null, null), snapshot.neighbors(99L))
        assertNull(snapshot.adjacent(99L, QueueDirection.Previous))
        assertNull(snapshot.adjacent(99L, QueueDirection.Next))
        assertFalse(snapshot.isAdjacent(99L, 10L, QueueDirection.Next))
    }

    @Test
    fun `duplicate ids keep order and resolve first occurrence`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(1L, 2L, 1L, 3L))

        assertEquals(listOf(1L, 2L, 1L, 3L), snapshot.ids)
        assertEquals(QueueNeighbors(1L, 0, null, 2L), snapshot.neighbors(1L))
        assertEquals(QueueNeighbors(2L, 1, 1L, 1L), snapshot.neighbors(2L))
        assertEquals(QueueNeighbors(3L, 3, 1L, null), snapshot.neighbors(3L))
        assertTrue(snapshot.isAdjacent(1L, 2L, QueueDirection.Next))
        assertTrue(snapshot.isAdjacent(2L, 1L, QueueDirection.Next))
        assertTrue(snapshot.isAdjacent(2L, 1L, QueueDirection.Previous))
    }

    @Test
    fun `mutating the input list after update does not affect the snapshot`() {
        val input = mutableListOf(1L, 2L, 3L)
        val snapshot = MediaQueueSnapshot.empty().updated(input)

        input.add(4L)
        input[0] = 99L

        assertEquals(listOf(1L, 2L, 3L), snapshot.ids)
        assertEquals(QueueNeighbors(1L, 0, null, 2L), snapshot.neighbors(1L))
        assertEquals(QueueNeighbors(99L, -1, null, null), snapshot.neighbors(99L))
    }

    @Test
    fun `identical content does not increment revision`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(1L, 2L, 3L))

        val same = snapshot.updated(listOf(1L, 2L, 3L))
        val sameFromMutable = snapshot.updated(mutableListOf(1L, 2L, 3L))

        assertEquals(1L, snapshot.revision)
        assertSame(snapshot, same)
        assertSame(snapshot, sameFromMutable)
    }

    @Test
    fun `empty update on empty snapshot keeps revision`() {
        val snapshot = MediaQueueSnapshot.empty()

        assertSame(snapshot, snapshot.updated(emptyList()))
    }

    @Test
    fun `reordering increments revision and changes neighbours`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(1L, 2L, 3L))

        val reordered = snapshot.updated(listOf(3L, 2L, 1L))

        assertEquals(2L, reordered.revision)
        assertEquals(listOf(3L, 2L, 1L), reordered.ids)
        assertEquals(QueueNeighbors(1L, 2, 2L, null), reordered.neighbors(1L))
        assertEquals(QueueNeighbors(3L, 0, null, 2L), reordered.neighbors(3L))
    }

    @Test
    fun `content changes each increment revision and shrinking updates neighbours`() {
        val first = MediaQueueSnapshot.empty().updated(listOf(1L, 2L))
        val second = first.updated(listOf(1L, 2L, 3L))
        val third = second.updated(listOf(1L, 3L))

        assertEquals(1L, first.revision)
        assertEquals(2L, second.revision)
        assertEquals(3L, third.revision)
        assertEquals(QueueNeighbors(1L, 0, null, 3L), third.neighbors(1L))
        assertEquals(QueueNeighbors(3L, 1, 1L, null), third.neighbors(3L))
    }

    @Test(expected = UnsupportedOperationException::class)
    fun `exposed ids list rejects mutation`() {
        val snapshot = MediaQueueSnapshot.empty().updated(listOf(1L, 2L, 3L))
        @Suppress("UNCHECKED_CAST")
        val mutable = snapshot.ids as MutableList<Long>
        mutable.clear()
    }
}

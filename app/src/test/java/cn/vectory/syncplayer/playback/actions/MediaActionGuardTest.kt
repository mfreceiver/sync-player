package cn.vectory.syncplayer.playback.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaActionGuardTest {

    private val guard = MediaActionGuard()

    @Test
    fun `duplicate action for the same media id is rejected while in flight`() {
        assertTrue(guard.tryBegin(1L))
        assertFalse(guard.tryBegin(1L))
    }

    @Test
    fun `different media ids guard actions independently`() {
        assertTrue(guard.tryBegin(1L))
        assertTrue(guard.tryBegin(2L))
        assertFalse(guard.tryBegin(1L))
        assertFalse(guard.tryBegin(2L))
    }

    @Test
    fun `finish releases the media id and repeated finish is safe`() {
        assertTrue(guard.tryBegin(1L))
        guard.finish(1L)
        guard.finish(1L)

        assertTrue(guard.tryBegin(1L))
        assertFalse(guard.tryBegin(1L))
    }

    @Test
    fun `finish of another media id does not release this one`() {
        assertTrue(guard.tryBegin(1L))
        assertTrue(guard.tryBegin(2L))

        guard.finish(1L)

        assertTrue(guard.tryBegin(1L))
        assertFalse(guard.tryBegin(2L))
    }

    @Test
    fun `refresh operations allocate monotonic tickets and stay independent per media id`() {
        val firstA = guard.nextRefresh(1L, loadGeneration = 10L)
        val firstB = guard.nextRefresh(2L, loadGeneration = 20L)
        val secondA = guard.nextRefresh(1L, loadGeneration = 11L)

        assertTrue(firstB.operation > firstA.operation)
        assertTrue(secondA.operation > firstB.operation)
        assertEquals(1L, firstA.mediaId)
        assertEquals(2L, firstB.mediaId)
        assertEquals(1L, secondA.mediaId)

        assertTrue(guard.isLatest(secondA))
        assertFalse(guard.isLatest(firstA))
        assertTrue(guard.isLatest(firstB))
    }

    @Test
    fun `new refresh for same media id supersedes old ticket`() {
        val first = guard.nextRefresh(4L, loadGeneration = 1L)
        val second = guard.nextRefresh(4L, loadGeneration = 1L)

        assertFalse(guard.isLatest(first))
        assertTrue(guard.isLatest(second))
    }

    @Test
    fun `unknown ticket is never latest`() {
        guard.nextRefresh(4L, loadGeneration = 1L)

        assertFalse(guard.isLatest(RefreshTicket(mediaId = 4L, operation = 99L, loadGeneration = 1L)))
        assertFalse(guard.isLatest(RefreshTicket(mediaId = 9L, operation = 1L, loadGeneration = 1L)))
    }

    @Test
    fun `starting an action does not disturb refresh validity`() {
        val ticket = guard.nextRefresh(6L, loadGeneration = 2L)

        assertTrue(guard.tryBegin(6L))
        assertTrue(guard.isLatest(ticket))
    }

    @Test
    fun `retiring a ticket prevents collision with future refreshes and preserves newer ones`() {
        val first = guard.nextRefresh(1L, loadGeneration = 1L)
        val other = guard.nextRefresh(2L, loadGeneration = 1L)
        guard.retire(first)

        assertFalse(guard.isLatest(first))
        assertTrue(guard.isLatest(other))

        val reissued = guard.nextRefresh(1L, loadGeneration = 1L)
        assertTrue(reissued.operation > first.operation)
        assertFalse(guard.isLatest(first))
        assertTrue(guard.isLatest(reissued))

        guard.retire(first)
        assertTrue(guard.isLatest(reissued))
    }
}

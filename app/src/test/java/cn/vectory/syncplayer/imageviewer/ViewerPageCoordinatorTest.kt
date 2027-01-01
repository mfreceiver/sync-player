package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerPageCoordinatorTest {
    private fun slot(id: Long, generation: Long = 0L) = ImageSlot(
        key = ImageSlotKey(id, generation),
        entity = null,
        metadata = MetadataState.Loading,
        decode = DecodeState.Empty,
        decodeKey = null,
        intrinsic = null,
    )

    private fun window() = ViewerWindow(
        revision = 1L,
        previous = slot(0L),
        current = slot(1L),
        next = slot(2L),
    )

    @Test fun requestAndCommitTransition() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        val transition = requireNotNull(coordinator.requestTurn(window, PageDirection.Previous))
        assertEquals(window.current.key, transition.source)
        assertEquals(window.previous?.key, transition.target)
        assertEquals(window.revision, transition.queueRevision)
        assertEquals(PageDirection.Previous, transition.direction)
        var calls = 0
        assertTrue(coordinator.complete(transition, window) { actual ->
            calls++
            assertEquals(transition, actual)
            true
        })
        assertEquals(1, calls)
        assertFalse(coordinator.complete(transition, window) { error("duplicate commit") })
    }

    @Test fun missingNeighbourReturnsNull() {
        val coordinator = ViewerPageCoordinator()
        val window = window().copy(previous = null, next = null)
        assertNull(coordinator.requestTurn(window, PageDirection.Previous))
        assertNull(coordinator.requestTurn(window, PageDirection.Next))
    }

    @Test fun targetDoesNotNeedToBeReady() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        assertFalse(requireNotNull(window.next).isDisplayReady())
        val transition = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        assertTrue(coordinator.complete(transition, window) { true })
    }

    @Test fun completionConsumesTransitionEvenWhenCommitReturnsFalse() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        val transition = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        var calls = 0
        assertFalse(coordinator.complete(transition, window) {
            calls++
            false
        })
        assertFalse(coordinator.complete(transition, window) {
            calls++
            true
        })
        assertEquals(1, calls)
    }

    @Test fun newerRequestMakesOldTokenStale() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        val old = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        val current = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        assertTrue(current.token > old.token)
        assertFalse(coordinator.complete(old, window) { error("stale commit") })
        assertTrue(coordinator.complete(current, window) { true })
    }

    @Test fun changedRevisionRejectsCommit() {
        assertRejected(window().copy(revision = 2L))
    }

    @Test fun changedSourceGenerationRejectsCommit() {
        assertRejected(window().copy(current = slot(1L, generation = 1L)))
    }

    @Test fun replacedOrMissingTargetRejectsCommit() {
        assertRejected(window().copy(next = slot(2L, generation = 1L)))
        assertRejected(window().copy(next = null))
    }

    @Test fun cancelRejectsLateCallbackAndDoesNotResetToken() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        val old = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        coordinator.cancel()
        assertFalse(coordinator.complete(old, window) { error("cancelled commit") })
        val next = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        assertTrue(next.token > old.token)
        assertTrue(coordinator.complete(next, window) { true })
    }

    @Test fun commitCannotReenterCompletion() {
        val coordinator = ViewerPageCoordinator()
        val window = window()
        val transition = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        assertTrue(coordinator.complete(transition, window) {
            assertFalse(coordinator.complete(transition, window) { error("reentrant commit") })
            true
        })
    }

    private fun assertRejected(changed: ViewerWindow) {
        val coordinator = ViewerPageCoordinator()
        val transition = requireNotNull(coordinator.requestTurn(window(), PageDirection.Next))
        assertFalse(coordinator.complete(transition, changed) { error("invalid commit") })
    }
}

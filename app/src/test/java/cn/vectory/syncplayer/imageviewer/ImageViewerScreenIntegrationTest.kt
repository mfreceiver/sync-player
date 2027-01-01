package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewerScreenIntegrationTest {
    private fun slot(id: Long) = ImageSlot(
        ImageSlotKey(id, id), null, MetadataState.Failed, DecodeState.Failed, null, null,
    )

    @Test fun coordinatorRejectsStaleTurnAndAllowsFailedPage() {
        val window = ViewerWindow(1L, null, slot(1), slot(2))
        val coordinator = ViewerPageCoordinator()
        assertNull(coordinator.requestTurn(window, PageDirection.Previous))
        val transition = requireNotNull(coordinator.requestTurn(window, PageDirection.Next))
        var commits = 0
        assertFalse(coordinator.complete(transition, window.copy(revision = 2L)) { commits++; true })
        assertTrue(coordinator.complete(transition, window) { commits++; true })
        assertEquals(1, commits)
    }

    @Test fun shareGuardRejectsReloadAndInvalidatedAttempt() {
        val guard = ViewerShareGuard()
        val first = ImageSlotKey(1L, 1L)
        val reload = ImageSlotKey(1L, 2L)
        val token = guard.begin(first)
        assertTrue(guard.isCurrent(token, first))
        assertFalse(guard.isCurrent(token, reload))
        guard.invalidate()
        assertFalse(guard.isCurrent(token, first))
    }
}

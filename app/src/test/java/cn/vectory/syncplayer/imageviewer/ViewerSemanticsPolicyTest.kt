package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerSemanticsPolicyTest {
    private fun entity(id: Long): VideoItemEntity = VideoItemEntity(
        id = id,
        relativePath = "$id.jpg",
        fileName = "$id.jpg",
        fileSize = 1,
    )

    private fun slot(
        id: Long,
        entity: VideoItemEntity? = entity(id),
        metadata: MetadataState = MetadataState.Ready,
        decode: DecodeState = DecodeState.Ready,
    ): ImageSlot = ImageSlot(
        key = ImageSlotKey(id, id),
        entity = entity,
        metadata = metadata,
        decode = decode,
        decodeKey = null,
        intrinsic = null,
    )

    private fun policy(window: ViewerWindow, scale: Float = ImageViewerZoom.MinScale) =
        resolveViewerSemanticsPolicy(window, scale)

    @Test fun singleImageOffersZoomButNoPageNavigation() {
        val result = policy(ViewerWindow(1, null, slot(1), null), scale = 2f)
        assertTrue(result.zoomInEnabled)
        assertTrue(result.zoomOutEnabled)
        assertFalse(result.previousEnabled)
        assertFalse(result.nextEnabled)
        assertEquals("1.jpg", result.currentFileName)
    }

    @Test fun firstPageOnlyOffersNext() {
        val result = policy(ViewerWindow(1, null, slot(1), slot(2)))
        assertFalse(result.previousEnabled)
        assertTrue(result.nextEnabled)
    }

    @Test fun middlePageOffersBothNeighbors() {
        val result = policy(ViewerWindow(1, slot(1), slot(2), slot(3)))
        assertTrue(result.previousEnabled)
        assertTrue(result.nextEnabled)
        assertEquals("2.jpg", result.currentFileName)
    }

    @Test fun lastPageOnlyOffersPrevious() {
        val result = policy(ViewerWindow(1, slot(1), slot(2), null))
        assertTrue(result.previousEnabled)
        assertFalse(result.nextEnabled)
    }

    @Test fun minScaleOnlyAllowsZoomingIn() {
        val result = policy(ViewerWindow(1, null, slot(1), null), scale = ImageViewerZoom.MinScale)
        assertTrue(result.zoomInEnabled)
        assertFalse(result.zoomOutEnabled)
    }

    @Test fun intermediateScaleAllowsBothZoomDirections() {
        val result = policy(ViewerWindow(1, null, slot(1), null), scale = 2.5f)
        assertTrue(result.zoomInEnabled)
        assertTrue(result.zoomOutEnabled)
    }

    @Test fun maxScaleOnlyAllowsZoomingOut() {
        val result = policy(ViewerWindow(1, null, slot(1), null), scale = ImageViewerZoom.MaxScale)
        assertFalse(result.zoomInEnabled)
        assertTrue(result.zoomOutEnabled)
    }

    @Test fun loadingPageDisablesZoomButKeepsNeighborNavigation() {
        val loadingStates = listOf(
            MetadataState.Loading to DecodeState.Loading,
            MetadataState.Loading to DecodeState.Empty,
            MetadataState.Ready to DecodeState.Loading,
        )
        for ((metadata, decode) in loadingStates) {
            val current = slot(2, metadata = metadata, decode = decode)
            val result = policy(ViewerWindow(1, slot(1), current, slot(3)), scale = 2f)
            assertFalse(result.zoomInEnabled)
            assertFalse(result.zoomOutEnabled)
            assertTrue(result.previousEnabled)
            assertTrue(result.nextEnabled)
        }
    }

    @Test fun failedPageDisablesZoomButKeepsNeighborNavigation() {
        val failedStates = listOf(
            MetadataState.Failed to DecodeState.Ready,
            MetadataState.Ready to DecodeState.Failed,
        )
        for ((metadata, decode) in failedStates) {
            val current = slot(2, metadata = metadata, decode = decode)
            val result = policy(ViewerWindow(1, slot(1), current, slot(3)), scale = 2f)
            assertFalse(result.zoomInEnabled)
            assertFalse(result.zoomOutEnabled)
            assertTrue(result.previousEnabled)
            assertTrue(result.nextEnabled)
        }
    }

    @Test fun missingCurrentEntityHasNoFileNameAndDisablesZoom() {
        val current = slot(2, entity = null)
        val result = policy(ViewerWindow(1, slot(1), current, slot(3)), scale = 2f)
        assertNull(result.currentFileName)
        assertFalse(result.zoomInEnabled)
        assertFalse(result.zoomOutEnabled)
        assertTrue(result.previousEnabled)
        assertTrue(result.nextEnabled)
    }
}

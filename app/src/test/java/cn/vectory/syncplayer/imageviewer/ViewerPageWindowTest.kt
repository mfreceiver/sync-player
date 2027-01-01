package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerPageWindowTest {
    private fun videoItem(id: Long) = VideoItemEntity(
        id = id,
        relativePath = "dir/img$id.jpg",
        fileName = "img$id.jpg",
        fileSize = 1024L,
    )

    private fun slot(
        imageId: Long,
        generation: Long = 0L,
        metadata: MetadataState = MetadataState.Ready,
        decode: DecodeState = DecodeState.Ready,
        entity: VideoItemEntity? = videoItem(imageId),
        decodeKey: ViewerDecodeKey? = null,
        intrinsic: GestureSize? = null,
    ) = ImageSlot(
        key = ImageSlotKey(imageId, generation),
        entity = entity,
        metadata = metadata,
        decode = decode,
        decodeKey = decodeKey,
        intrinsic = intrinsic,
    )

    private fun window(
        previous: ImageSlot? = null,
        current: ImageSlot = slot(1L),
        next: ImageSlot? = null,
        revision: Long = 0L,
    ) = ViewerWindow(revision = revision, previous = previous, current = current, next = next)

    @Test fun allSlotsKeepsAtMostThreeSlots() {
        val three = window(previous = slot(0L), current = slot(1L), next = slot(2L))
        assertEquals(3, three.allSlots().size)
        assertEquals(listOf(0L, 1L, 2L), three.allSlots().map { it.key.imageId })

        val single = window()
        assertEquals(1, single.allSlots().size)
        assertEquals(1L, single.allSlots().single().key.imageId)
    }

    @Test fun availabilityReflectsMissingNeighbours() {
        val both = window(previous = slot(0L), next = slot(2L))
        assertEquals(PageAvailability(previous = true, next = true), both.availability())

        val first = window(previous = null, next = slot(1L))
        assertEquals(PageAvailability(previous = false, next = true), first.availability())

        val last = window(previous = slot(0L), next = null)
        assertEquals(PageAvailability(previous = true, next = false), last.availability())

        val only = window(previous = null, next = null)
        assertEquals(PageAvailability(previous = false, next = false), only.availability())
    }

    @Test fun slotReturnsMatchingNeighbour() {
        val previous = slot(0L)
        val next = slot(2L)
        val win = window(previous = previous, next = next)
        assertEquals(previous, win.slot(PageDirection.Previous))
        assertEquals(next, win.slot(PageDirection.Next))

        val only = window()
        assertNull(only.slot(PageDirection.Previous))
        assertNull(only.slot(PageDirection.Next))
    }

    @Test fun slotKeyDistinguishesGenerationForSameImageId() {
        val first = ImageSlotKey(imageId = 7L, generation = 1L)
        val second = ImageSlotKey(imageId = 7L, generation = 2L)
        assertNotEquals(first, second)
    }

    @Test fun decodeKeyDistinguishesKindRevisionAndSize() {
        val baseSlot = ImageSlotKey(imageId = 3L, generation = 1L)
        val base = ViewerDecodeKey(
            slot = baseSlot,
            revision = 1L,
            widthPx = 1080,
            heightPx = 1920,
            kind = ImageRequestKind.Thumbnail,
        )
        assertEquals(base, base.copy())

        assertNotEquals(base, base.copy(kind = ImageRequestKind.Full))
        assertNotEquals(base, base.copy(revision = 2L))
        assertNotEquals(base, base.copy(widthPx = 540))
        assertNotEquals(base, base.copy(heightPx = 960))
        assertNotEquals(base, base.copy(slot = baseSlot.copy(generation = 2L)))
    }

    @Test fun isDisplayReadyRequiresReadyMetadataReadyDecodeAndEntity() {
        assertTrue(slot(1L).isDisplayReady())
        assertFalse(slot(1L, metadata = MetadataState.Loading).isDisplayReady())
        assertFalse(slot(1L, metadata = MetadataState.Failed).isDisplayReady())
        assertFalse(slot(1L, decode = DecodeState.Empty).isDisplayReady())
        assertFalse(slot(1L, decode = DecodeState.Loading).isDisplayReady())
        assertFalse(slot(1L, decode = DecodeState.Failed).isDisplayReady())
        assertFalse(slot(1L, entity = null).isDisplayReady())
    }

    @Test fun viewerTransformDefaultsToRest() {
        val transform = ViewerTransform()
        assertEquals(1f, transform.zoom.scale)
        assertEquals(0f, transform.zoom.offsetX)
        assertEquals(0f, transform.zoom.offsetY)
        assertEquals(0f, transform.rawPageX)
        assertEquals(0f, transform.pullY)
        assertEquals(ZoomPanState(), transform.zoom)
    }
}

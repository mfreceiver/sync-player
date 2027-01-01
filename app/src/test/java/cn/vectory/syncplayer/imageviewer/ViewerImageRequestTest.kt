package cn.vectory.syncplayer.imageviewer

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.provider.MediaUris
import coil.request.CachePolicy
import coil.size.Precision
import coil.size.Size
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ViewerImageRequestTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val entity = VideoItemEntity(
        id = 1L, relativePath = "image.jpg", fileName = "image.jpg", fileSize = 100L,
        dateSynced = 200L, generation = "generation",
    )
    private val key = ViewerDecodeKey(ImageSlotKey(1L, 1L), 1L, 100, 200, ImageRequestKind.Full)

    private fun request(item: VideoItemEntity = entity, decodeKey: ViewerDecodeKey = key) =
        buildViewerImageRequest(context, item, decodeKey)

    @Test fun requestUsesCorrectUriAndCachePolicies() {
        val full = request()
        val thumbnail = request(decodeKey = key.copy(kind = ImageRequestKind.Thumbnail))
        assertEquals(MediaUris.mediaUri(entity.id), full.data)
        assertEquals(MediaUris.thumbUri(entity.id), thumbnail.data)
        assertEquals(CachePolicy.DISABLED, full.diskCachePolicy)
        assertEquals(CachePolicy.DISABLED, thumbnail.diskCachePolicy)
        assertEquals(CachePolicy.ENABLED, full.memoryCachePolicy)
        assertEquals(Precision.AUTOMATIC, full.precision)
    }

    @Test fun requestUsesMeasuredSize() = runBlocking {
        assertEquals(Size(100, 200), request().sizeResolver.size())
    }

    @Test fun cacheIdentityTracksContentSizeAndKindButNotRequestLifetime() {
        val baseline = request().memoryCacheKey
        assertEquals(baseline, request(decodeKey = key.copy(revision = 2L)).memoryCacheKey)
        assertEquals(baseline, request(decodeKey = key.copy(slot = key.slot.copy(generation = 2L))).memoryCacheKey)
        listOf(
            request(entity.copy(id = 2L)),
            request(entity.copy(dateSynced = 201L)),
            request(entity.copy(fileSize = 101L)),
            request(entity.copy(generation = "other")),
            request(entity.copy(generation = null)),
            request(decodeKey = key.copy(widthPx = 101)),
            request(decodeKey = key.copy(heightPx = 201)),
            request(decodeKey = key.copy(kind = ImageRequestKind.Thumbnail)),
        ).forEach { assertNotEquals(baseline, it.memoryCacheKey) }
    }

    @Test fun nonPositiveDimensionsAreRejected() {
        listOf(0 to 200, -1 to 200, 100 to 0, 100 to -1).forEach { (width, height) ->
            assertThrows(IllegalArgumentException::class.java) {
                request(decodeKey = key.copy(widthPx = width, heightPx = height))
            }
        }
    }

    private fun slot(id: Long, item: VideoItemEntity? = entity, metadata: MetadataState = MetadataState.Ready) =
        ImageSlot(ImageSlotKey(id, 1L), item, metadata, DecodeState.Empty, null, null)

    @Test fun neighborPrefersDirectionAndDefaultsToNext() {
        val previous = slot(2L)
        val next = slot(3L)
        val window = ViewerWindow(1L, previous, slot(1L), next)
        assertEquals(previous.key, fullDecodeNeighbor(window, PageDirection.Previous))
        assertEquals(next.key, fullDecodeNeighbor(window, PageDirection.Next))
        assertEquals(next.key, fullDecodeNeighbor(window, null))
        assertEquals(previous.key, fullDecodeNeighbor(window.copy(next = null), null))
        assertNull(fullDecodeNeighbor(window.copy(previous = null, next = null), null))
    }

    @Test fun neighborSkipsMissingEntityAndUnreadyMetadata() {
        val previous = slot(2L)
        val window = ViewerWindow(1L, previous, slot(1L), slot(3L, item = null))
        assertEquals(previous.key, fullDecodeNeighbor(window, PageDirection.Next))
        assertEquals(previous.key, fullDecodeNeighbor(window, null))
        assertNull(fullDecodeNeighbor(window.copy(previous = slot(2L, metadata = MetadataState.Loading)), null))
        assertNull(fullDecodeNeighbor(window.copy(previous = slot(2L, metadata = MetadataState.Failed)), null))
    }
}

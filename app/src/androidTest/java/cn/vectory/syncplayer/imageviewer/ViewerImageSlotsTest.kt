package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerImageSlotsTest {
    @get:Rule val rule = createComposeRule()

    private fun slot(id: Long): ImageSlot = ImageSlot(
        key = ImageSlotKey(id, id),
        entity = VideoItemEntity(id = id, relativePath = "$id.jpg", fileName = "$id.jpg", fileSize = 1),
        metadata = MetadataState.Ready,
        decode = DecodeState.Empty,
        decodeKey = null,
        intrinsic = null,
    )

    @Test fun requestsChangeOnlyWhenDragDirectionChanges() {
        val window = ViewerWindow(1, slot(1), slot(2), slot(3))
        var transform by mutableStateOf(ViewerTransform())
        val requests = mutableListOf<Pair<Long, ImageRequestKind>>()
        rule.setContent {
            ViewerImageSlots(
                window = window,
                viewport = GestureSize(100f, 100f),
                transform = { transform },
                beginDecode = { key, _, _, kind -> requests.add(key.imageId to kind); null },
                completeDecode = { _, _, _ -> true },
                modifier = Modifier.size(100.dp),
            )
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(1, requests.count { it == (2L to ImageRequestKind.Full) })
            assertEquals(1, requests.count { it == (1L to ImageRequestKind.Thumbnail) })
            assertEquals(1, requests.count { it == (3L to ImageRequestKind.Thumbnail) })
            assertEquals(1, requests.count { it == (3L to ImageRequestKind.Full) })
            transform = ViewerTransform(rawPageX = 10f)
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(1, requests.count { it == (1L to ImageRequestKind.Full) })
            transform = ViewerTransform(rawPageX = 20f, pullY = 10f, zoom = ZoomPanState(scale = 2f))
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(1, requests.count { it == (1L to ImageRequestKind.Full) })
            assertEquals(1, requests.count { it == (2L to ImageRequestKind.Full) })
            assertTrue(requests.size == 5)
        }
    }

    @Test fun zeroViewportDoesNotBeginRequests() {
        val requests = mutableListOf<ImageSlotKey>()
        rule.setContent {
            ViewerImageSlots(
                window = ViewerWindow(1, slot(1), slot(2), slot(3)),
                viewport = GestureSize(0f, 100f),
                transform = { ViewerTransform() },
                beginDecode = { key, _, _, _ -> requests.add(key); null },
                completeDecode = { _, _, _ -> true },
                modifier = Modifier.size(100.dp),
            )
        }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue(requests.isEmpty()) }
    }
}

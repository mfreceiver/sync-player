package cn.vectory.syncplayer.playback.queue

import org.junit.Assert.assertEquals
import org.junit.Test

class AnchoredIdQueueTest {

    private val queue = AnchoredIdQueue()

    @Test
    fun `wrong anchor does not consume and leaves the payload for its own target`() {
        queue.setIds(1L, listOf(1L, 2L))
        assertEquals(listOf(1L, 2L), queue.getIds())

        assertEquals(emptyList<Long>(), queue.consumeIds(2L))
        assertEquals(listOf(1L, 2L), queue.getIds())

        assertEquals(listOf(1L, 2L), queue.consumeIds(1L))
    }

    @Test
    fun `consumeIds is one-shot`() {
        queue.setIds(1L, listOf(1L, 2L))

        assertEquals(listOf(1L, 2L), queue.consumeIds(1L))
        assertEquals(emptyList<Long>(), queue.consumeIds(1L))
        assertEquals(emptyList<Long>(), queue.getIds())
    }

    @Test
    fun `video queue and image queue sharing an anchor stay isolated`() {
        val videoQueue = VideoQueue()
        val imageQueue = ImageQueue()

        videoQueue.setIds(1L, listOf(7L))

        assertEquals(listOf(7L), videoQueue.getIds())
        assertEquals(emptyList<Long>(), imageQueue.getIds())
        assertEquals(emptyList<Long>(), imageQueue.consumeIds(1L))

        assertEquals(listOf(7L), videoQueue.consumeIds(1L))
        assertEquals(emptyList<Long>(), videoQueue.getIds())
        assertEquals(emptyList<Long>(), imageQueue.getIds())
        assertEquals(emptyList<Long>(), imageQueue.consumeIds(1L))
    }
}

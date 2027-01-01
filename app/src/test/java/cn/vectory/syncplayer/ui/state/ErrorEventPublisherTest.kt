package cn.vectory.syncplayer.ui.state

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorEventPublisherTest {
    @Test
    fun showAssignsIncreasingSeqToRepeatedMessages() {
        val publisher = ErrorEventPublisher()

        publisher.show("same error")
        val first = checkNotNull(publisher.events.value)
        publisher.show("same error")
        val second = checkNotNull(publisher.events.value)

        assertEquals("same error", first.message)
        assertEquals("same error", second.message)
        assertTrue(second.seq > first.seq)
    }

    @Test
    fun legacyFlowAssignmentProducesDistinctEvents() {
        val published = mutableListOf<ErrorEvent?>()
        val publisher = ErrorEventPublisher { published += it }

        publisher.legacyFlow.value = "same error"
        publisher.legacyFlow.value = "same error"

        assertEquals(2, published.size)
        val first = checkNotNull(published[0])
        val second = checkNotNull(published[1])
        assertEquals("same error", first.message)
        assertEquals("same error", second.message)
        assertTrue(second.seq > first.seq)
        assertEquals(second, publisher.events.value)
        assertEquals("same error", publisher.legacyFlow.value)
    }

    @Test
    fun clearWithStaleSeqKeepsNewerError() {
        val published = mutableListOf<ErrorEvent?>()
        val publisher = ErrorEventPublisher { published += it }

        publisher.show("first")
        val oldSeq = checkNotNull(publisher.events.value).seq
        publisher.show("second")
        val newEvent = checkNotNull(publisher.events.value)

        publisher.clear(oldSeq)
        assertEquals(newEvent, publisher.events.value)
        assertEquals(2, published.size)

        publisher.clear(newEvent.seq)
        assertNull(publisher.events.value)
        assertEquals(3, published.size)
        assertNull(published.last())
    }

    @Test
    fun clearWithoutExpectedSeqClearsCurrentError() {
        val published = mutableListOf<ErrorEvent?>()
        val publisher = ErrorEventPublisher { published += it }

        publisher.show("visible")
        publisher.clear()

        assertNull(publisher.events.value)
        assertEquals(2, published.size)
        assertEquals("visible", published.first()?.message)
        assertNull(published.last())
    }

    @Test
    fun publishCallbackReceivesEventsSynchronously() {
        val published = mutableListOf<ErrorEvent?>()
        val publisher = ErrorEventPublisher { published += it }

        publisher.show("sync")
        val event = publisher.events.value
        assertEquals(listOf(event), published)

        publisher.clear(checkNotNull(event).seq)
        assertEquals(listOf(event, null), published)
    }

    @Test
    fun reentrantCollectorKeepsCallbackAndStateFlowAligned() = runTest {
        var projected: ErrorEvent? = null
        val callbacks = mutableListOf<ErrorEvent?>()
        val publisher = ErrorEventPublisher {
            projected = it
            callbacks += it
        }
        val job = launch(context = Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            publisher.events.collect { event ->
                if (event?.message == "A") {
                    publisher.show("B")
                }
            }
        }
        try {
            publisher.show("A")
            val latest = checkNotNull(publisher.events.value)
            assertEquals("B", latest.message)
            assertEquals(latest, projected)
            assertEquals(latest, callbacks.last())
        } finally {
            job.cancel()
        }
    }
}

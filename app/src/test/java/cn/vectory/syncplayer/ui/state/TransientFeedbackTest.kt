package cn.vectory.syncplayer.ui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransientFeedbackTest {
    @Test
    fun valueExpiresExactlyAtDuration() = runTest {
        var current: String? = null
        val feedback = TransientFeedback<String>(this) { current = it }

        feedback.show("saved")
        assertEquals("saved", current)

        advanceTimeBy(749)
        runCurrent()
        assertNotNull(current)

        advanceTimeBy(1)
        runCurrent()
        assertNull(current)
    }

    @Test
    fun newerValueIsNotClearedByOlderTimer() = runTest {
        var current: String? = null
        val feedback = TransientFeedback<String>(this) { current = it }

        feedback.show("first", durationMs = 1000L)
        advanceTimeBy(400)
        runCurrent()

        feedback.show("second", durationMs = 1000L)
        assertEquals("second", current)

        advanceTimeBy(601)
        runCurrent()
        assertEquals("second", current)

        advanceTimeBy(399)
        runCurrent()
        assertNull(current)
    }

    @Test
    fun repeatedShowOfSameValueResetsTimer() = runTest {
        var current: String? = null
        val feedback = TransientFeedback<String>(this) { current = it }

        feedback.show("same", durationMs = 1000L)
        advanceTimeBy(800)
        runCurrent()

        feedback.show("same", durationMs = 1000L)
        advanceTimeBy(800)
        runCurrent()
        assertEquals("same", current)

        advanceTimeBy(200)
        runCurrent()
        assertNull(current)
    }

    @Test
    fun clearInvalidatesPendingTimerAndPublishesNull() = runTest {
        val published = mutableListOf<String?>()
        val feedback = TransientFeedback<String>(this) { published += it }

        feedback.show("visible", durationMs = 1000L)
        feedback.clear()
        advanceTimeBy(2000)
        runCurrent()

        assertEquals(listOf("visible", null), published)
    }

    @Test
    fun clearIfCurrentClearsOnlyMatchingToken() = runTest {
        val published = mutableListOf<String?>()
        val feedback = TransientFeedback<String>(this) { published += it }

        val firstToken = feedback.show("first", durationMs = 1000L)
        val secondToken = feedback.show("second", durationMs = 1000L)

        feedback.clearIfCurrent(firstToken)
        assertEquals(listOf("first", "second"), published)

        feedback.clearIfCurrent(secondToken)
        assertEquals(listOf("first", "second", null), published)
    }

    @Test
    fun clearIfCurrentIsNoOpAfterExpiry() = runTest {
        val published = mutableListOf<String?>()
        val feedback = TransientFeedback<String>(this) { published += it }

        val token = feedback.show("ephemeral", durationMs = 500L)
        advanceTimeBy(500)
        runCurrent()
        feedback.clearIfCurrent(token)

        assertEquals(listOf("ephemeral", null), published)
    }

    @Test
    fun nonPositiveDurationPublishesWithoutAutoExpiry() = runTest {
        var current: String? = null
        val feedback = TransientFeedback<String>(this) { current = it }

        feedback.show("sticky", durationMs = 0L)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("sticky", current)

        feedback.clear()
        assertNull(current)
    }
}

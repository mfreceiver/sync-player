package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * 共用收尾边界（`CleanupBoundary`）在两张衔接表之外的单点契约（设计稿《astra-cleanup》§1①/§2）：
 * 同一实例不做自我抑制、已有 suppressed 的在飞异常被后来的 Error 接任时整棵树随行、
 * 取消之后的普通失败挂在原取消下、块提前正常结束、处理器正常返回但主体是取消时重抛原取消，
 * 以及 WARN 后端自身失败的四种去向。
 */
class CleanupBoundaryEdgeTest {

    @Before
    fun resetLog() = DebugLogger.clear()

    @After
    fun restoreLogBackend() = unmockkObject(DebugLogger)

    private val cancellation = CancellationException("stop-message")
    private val business = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
    private val ordinary = IllegalStateException("ordinary-message")
    private val error = OutOfMemoryError("error-message")

    private suspend fun escapeOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    private fun warnings() =
        DebugLogger.snapshot().filter { it.level == DebugLogger.Level.WARN && it.message.startsWith(LABEL) }

    @Test
    fun `the same instance escaping the handler is not suppressed onto itself`() = runTest {
        val thrown = escapeOf {
            CleanupBoundary.withCleanup(LABEL, {}) {
                CleanupBoundary.handling(business) { throw business }
            }
        }

        assertSame(business, thrown)
        assertEquals(0, business.suppressed.size)
    }

    @Test
    fun `the same instance escaping the close is not suppressed onto itself`() = runTest {
        val thrown = escapeOf {
            CleanupBoundary.withCleanup(LABEL, { throw business }) { throw business }
        }

        assertSame(business, thrown)
        assertEquals(0, business.suppressed.size)
    }

    @Test
    fun `identity is skipped per merge so a repeated instance is appended again`() = runTest {
        // 「同一实例跳过」只比较单次合流的两个对象，不做跨合流的去重：处理块的 O 挂到 S 下之后，
        // 收尾再抛出同一个 O 是另一次合流 ⇒ 再次追加（S[O, O]）。
        val thrown = escapeOf {
            CleanupBoundary.withCleanup(LABEL, { throw ordinary }) {
                CleanupBoundary.handling(business) { throw ordinary }
            }
        }

        assertSame(business, thrown)
        assertEquals(listOf<Any>(ordinary, ordinary), business.suppressed.toList())
        assertEquals(0, warnings().size)
    }

    @Test
    fun `a later error takes over an in-flight failure together with the tree it already carries`() = runTest {
        // 第一段：业务异常的处理逃出普通失败 ⇒ S[O]；第二段：收尾再抛 Error ⇒ E[S[O]]，原有的树原样随行。
        val inFlight = escapeOf { CleanupBoundary.handling(business) { throw ordinary } }!!
        assertSame(business, inFlight)

        val thrown = escapeOf { CleanupBoundary.finish(inFlight, LABEL) { throw error } }

        assertSame(error, thrown)
        assertEquals(listOf<Any>(business), error.suppressed.toList())
        assertEquals(listOf<Any>(ordinary), business.suppressed.toList())
        assertEquals(0, warnings().size)
    }

    @Test
    fun `an ordinary close failure after a cancellation stays under the original cancellation`() = runTest {
        val thrown = escapeOf { CleanupBoundary.finish(cancellation, LABEL) { throw ordinary } }

        assertSame(cancellation, thrown)
        assertEquals(listOf<Any>(ordinary), cancellation.suppressed.toList())
        assertEquals(0, warnings().size)
    }

    @Test
    fun `a block that ends early keeps its value and still closes once`() = runTest {
        var closes = 0
        val early = true

        val value = CleanupBoundary.withCleanup(LABEL, { closes++ }) {
            if (early) return@withCleanup 7
            0
        }

        assertEquals(7, value)
        assertEquals(1, closes)
    }

    @Test
    fun `handling rethrows the original cancellation even when its block returns`() = runTest {
        val thrown = escapeOf { CleanupBoundary.handling(cancellation) { "value" } }

        assertSame(cancellation, thrown)
        assertEquals(0, cancellation.suppressed.size)
    }

    @Test
    fun `handling returns the block value for an ordinary reason`() = runTest {
        val value = CleanupBoundary.handling(ordinary) { "value" }

        assertEquals("value", value)
        assertEquals(0, ordinary.suppressed.size)
    }

    @Test
    fun `finish with a clean close does nothing`() = runTest {
        var closes = 0

        CleanupBoundary.finish(business, LABEL) { closes++ }
        CleanupBoundary.finish(null, LABEL) { closes++ }

        assertEquals(2, closes)
        assertEquals(0, warnings().size)
    }

    // ---- WARN 后端自身失败：只尝试一次。 ----

    @Test
    fun `an ordinary failure of the warn backend drops the record and keeps the value`() = runTest {
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws IllegalStateException("backend")

        val value = CleanupBoundary.withCleanup(LABEL, { throw ordinary }) { "value" }

        assertEquals("value", value)
        assertEquals(0, ordinary.suppressed.size)
        // 后端只尝试一次（不做重试）。
        verify(exactly = 1) { DebugLogger.w(any(), any(), any()) }
    }

    @Test
    fun `a cancellation raised by the warn backend propagates and carries the close failure`() = runTest {
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws cancellation

        val thrown = escapeOf { CleanupBoundary.withCleanup(LABEL, { throw ordinary }) { "value" } }

        assertSame(cancellation, thrown)
        assertEquals(listOf<Any>(ordinary), cancellation.suppressed.toList())
        verify(exactly = 1) { DebugLogger.w(any(), any(), any()) }
    }

    @Test
    fun `an error raised by the warn backend propagates and carries the close failure`() = runTest {
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws error

        val thrown = escapeOf { CleanupBoundary.withCleanup(LABEL, { throw ordinary }) { "value" } }

        assertSame(error, thrown)
        assertEquals(listOf<Any>(ordinary), error.suppressed.toList())
        verify(exactly = 1) { DebugLogger.w(any(), any(), any()) }
    }

    @Test
    fun `an ordinary close failure without an in-flight failure warns once and keeps the value`() = runTest {
        val value = CleanupBoundary.withCleanup(LABEL, { throw ordinary }) { "value" }

        assertEquals("value", value)
        assertEquals(1, warnings().size)
        assertEquals(0, ordinary.suppressed.size)
        assertNull(escapeOf { CleanupBoundary.finish(null, LABEL) {} })
        assertEquals(1, warnings().size)
    }

    private companion object {
        const val LABEL = "SCAN disconnect"
    }
}

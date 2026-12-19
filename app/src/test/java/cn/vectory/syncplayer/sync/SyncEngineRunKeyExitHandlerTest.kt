package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1 收尾断开规则·处理器自身逸出（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * CE／普通异常处理器在清行或发布回执之前逸出 Error 时，紧急回执沿用处理器已经选定的结果：
 * CE 处理器已接收 → CANCELLED；普通异常处理器已进入 → 沿用它的 outcome 与 code（无结构化码取 UNKNOWN）。
 * 行随后由紧急清行补清，同一个 key 不能再被重放。
 */
class SyncEngineRunKeyExitHandlerTest : SyncEngineRunKeyExitFixture() {

    @Test
    fun `error in the cancellation handler before its receipt keeps the cancellation and finishes the cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            // 空间预检在管线入口的 try 之外：CE 直接到达引擎的 CE 处理器。
            coEvery { port.usableSpace(any()) } throws CancellationException("stop")
            val boom = EngineBoom()
            markCancelledFailsOnce(boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertCancelledReceipt(RunCounts(notStarted = 1))
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
        }

    @Test
    fun `cancellation after a successful pipeline whose cleanup fails first stays cancelled`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { sweeper.sweep() } throws CancellationException("stop")
        val boom = EngineBoom()
        markCancelledFailsOnce(boom)

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        assertCancelledReceipt(RunCounts(done = 1))
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
        assertNull(engine.consumePendingTask(1))
    }

    @Test
    fun `error in the exception handler before its receipt keeps the structured code`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        coEvery { port.usableSpace(any()) } throws SyncException(
            SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD
        )
        val boom = EngineBoom()
        markCancelledFailsOnce(boom)

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        assertFailedReceipt(SyncErrorCode.STORAGE_IO_TRANSIENT)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertNull(engine.consumePendingTask(1))
    }

    @Test
    fun `error in the exception handler for a failure without a structured code reports UNKNOWN`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { port.usableSpace(any()) } throws IllegalStateException("space")
            val boom = EngineBoom()
            markCancelledFailsOnce(boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertFailedReceipt(SyncErrorCode.UNKNOWN)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
        }

    @Test
    fun `error before the cancellation handler receipt takes effect republishes for review without extra cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { port.usableSpace(any()) } throws CancellationException("stop")
            val boom = EngineBoom("receipt-before")
            throwOnceAt(SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(2, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
            coVerify(exactly = 1) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    @Test
    fun `error after the cancellation handler receipt took effect keeps the first receipt without extra cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { port.usableSpace(any()) } throws CancellationException("stop")
            val boom = EngineBoom("receipt-after")
            var publishedBeforeThrow: SyncRunReceipt? = null
            engine.runKeyExitProbe = { hit ->
                exitTrace += hit
                if (hit == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHED && publishedBeforeThrow == null) {
                    publishedBeforeThrow = receipt()
                    throw boom
                }
            }

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertSame(publishedBeforeThrow, receipt)
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1), receipt.counts)
            assertFalse(receipt.reviewRequired)
            assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
            coVerify(exactly = 1) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    @Test
    fun `error before the exception handler receipt takes effect republishes for review without extra cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { port.usableSpace(any()) } throws SyncException(
                SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD
            )
            val boom = EngineBoom("receipt-before")
            throwOnceAt(SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_IO_TRANSIENT), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(2, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
            coVerify(exactly = 1) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    @Test
    fun `error after the exception handler receipt took effect keeps the first receipt without extra cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { port.usableSpace(any()) } throws SyncException(
                SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD
            )
            val boom = EngineBoom("receipt-after")
            var publishedBeforeThrow: SyncRunReceipt? = null
            engine.runKeyExitProbe = { hit ->
                exitTrace += hit
                if (hit == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHED && publishedBeforeThrow == null) {
                    publishedBeforeThrow = receipt()
                    throw boom
                }
            }

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertSame(publishedBeforeThrow, receipt)
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_IO_TRANSIENT), receipt.counts)
            assertFalse(receipt.reviewRequired)
            assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertNull(engine.consumePendingTask(1))
            coVerify(exactly = 1) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    /** CE 处理器已接收后补发的回执：CANCELLED、沿用最近交付的 [counts]、要求复核。 */
    private fun assertCancelledReceipt(counts: RunCounts) {
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
        assertEquals(counts, receipt.counts)
        assertTrue(receipt.reviewRequired)
    }

    /** 普通异常处理器已进入后补发的回执：FAILED、沿用处理器的 [code]、要求复核。 */
    private fun assertFailedReceipt(code: SyncErrorCode) {
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = code), receipt.counts)
        assertTrue(receipt.reviewRequired)
    }
}

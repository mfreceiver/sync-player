package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Q1 收尾断开规则·回执补发（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 管线已交回 Boolean 之后逸出 Error，紧急回执沿用它交回的业务结果、完整计数与原 code；
 * 回执已经发布过（同 key）时不发第二次；另一 nonce 的旧回执不算数。
 */
class SyncEngineRunKeyExitDeliveryTest : SyncEngineRunKeyExitFixture() {

    @Test
    fun `sweep error after a successful pipeline keeps the success receipt and clears the rows`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            coEvery { sweeper.sweep() } throws boom

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertSuccessReceipt()
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
            assertNull(engine.activeRunKey(1))
        }

    @Test
    fun `error raised by the sweep warning after a successful pipeline keeps the success receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            coEvery { sweeper.sweep() } throws IOException("sweep")
            debugLoggerThrows(onWarning = boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertSuccessReceipt()
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
        }

    @Test
    fun `sweep error after a delivered storage failure keeps the delivered failure receipt`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        reportVolumeUnavailable()
        val boom = EngineBoom()
        coEvery { sweeper.sweep() } throws boom

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_UNAVAILABLE), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
    }

    @Test
    fun `control - the same storage failure without the sweep error publishes the same outcome and counts`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            reportVolumeUnavailable()

            val success = engine.consumeAndExecute(key).second

            assertFalse(success)
            val receipt = checkNotNull(receipt())
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_UNAVAILABLE), receipt.counts)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        }

    @Test
    fun `control - a receipt published just before the delivery error is kept as it was published`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            throwOnceAt(SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHED, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            // 已发布的回执原样保留：紧急分支不改它的复核标记，也不发第二次。
            assertSuccessReceipt(reviewRequired = false)
            assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            // 普通结清已经做完：紧急收尾不再碰 DAO。
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    @Test
    fun `control - an error at the delivery of the decided result changes nothing already settled`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            throwAlwaysAt(SyncEngine.RunKeyExitPoint.RESULT_DELIVERED, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertSuccessReceipt(reviewRequired = false)
            assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        }

    @Test
    fun `a receipt of an older key for the same relation does not block the emergency publication`() =
        runTest(dispatcher) {
            publishReceiptForAnOlderKey()
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            coEvery { pending.markCompleted(1) } throws boom

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            // 旧 nonce 的回执已被本 key 的紧急回执替换。
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
            assertEquals(RunCounts(done = 1), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(2, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        }

    /** 管线成功后正常交付的回执：SUCCESS、完整计数；[reviewRequired] 是它发布时的复核标记。 */
    private fun assertSuccessReceipt(reviewRequired: Boolean = true) {
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        assertEquals(RunCounts(done = 1), receipt.counts)
        assertEquals(reviewRequired, receipt.reviewRequired)
    }
}

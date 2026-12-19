package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1 收尾断开规则·回执补发的身份两处（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 行身份尚不可知时逸出 Error 不碰行、补发复核回执；行身份不符或计划复核已判定时逸出 Error，
 * 回执与保留／清除的行都按已判定的结论落地。
 */
class SyncEngineRunKeyExitIdentityTest : SyncEngineRunKeyExitFixture() {

    @Test
    fun `error before the row identity is known leaves the rows untouched and publishes a review receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            val queued = persisted
            val boom = EngineBoom()
            coEvery { pending.getByRelationId(1) } throws boom

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertNull(engine.activeRunKey(1))
            assertEquals(queued, persisted)
            coVerify(exactly = 0) { pending.markRunning(1) }
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
            assertTrue(receipt.reviewRequired)
        }

    @Test
    fun `error before the review receipt of an identity mismatch is published lands the decision and keeps the rows`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            persisted = persisted.map { it.copy(status = "RUNNING") }
            val mismatching = persisted
            val boom = EngineBoom()
            throwOnceAt(SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertEquals(mismatching, persisted)
            coVerify(exactly = 0) { pending.markRunning(1) }
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
            assertNull(engine.activeRunKey(1))
            // 原发布失败之后只补发一次；补发的是同一结论：复核失败、没有 code。
            assertEquals(2, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1), receipt.counts)
            assertTrue(receipt.reviewRequired)
        }

    @Test
    fun `control - error right after the receipt publication of an identity mismatch keeps the mismatching rows`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            persisted = persisted.map { it.copy(status = "RUNNING") }
            val mismatching = persisted
            val boom = EngineBoom()
            throwOnceAt(SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHED, boom)

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            assertEquals(mismatching, persisted)
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1), receipt.counts)
            assertTrue(receipt.reviewRequired)
        }

    @Test
    fun `error at the plan review settle keeps the review decision and clears the rows`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan(confirmed = false)
        forgetRecordedCalls()
        val boom = EngineBoom()
        coEvery { pending.markFailed(1) } throws boom

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        assertNull(engine.activeRunKey(1))
        coVerify(exactly = 0) { client.connect(any(), any()) }
        val receipt = checkNotNull(receipt())
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
    }

    @Test
    fun `error before guarded run entry on a single-action task publishes a review receipt and preserves rows`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            verifyGuardedRunEntryFailure(key, expectedNotStarted = 1)
        }

    @Test
    fun `error before guarded run entry on a two-action task reports both actions not started`() =
        runTest(dispatcher) {
            val key = queueDownloadAndMirrorRemovalPlan()
            verifyGuardedRunEntryFailure(key, expectedNotStarted = 2)
        }

    private suspend fun verifyGuardedRunEntryFailure(key: RunKey, expectedNotStarted: Int) {
        val queued = persisted
        val progressBefore = engine.progress.value
        val framesBefore = frames.size
        forgetRecordedCalls()
        val boom = LinkageError("guarded-run-allocation-$expectedNotStarted")
        throwOnceAt(SyncEngine.RunKeyExitPoint.GUARDED_RUN_ENTER, boom)

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        val receipt = checkNotNull(receipt())
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = expectedNotStarted, code = SyncErrorCode.UNKNOWN), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
        assertNull(engine.activeRunKey(1))
        assertEquals(progressBefore, engine.progress.value)
        assertEquals(progressBefore.isRunning, engine.progress.value.isRunning)
        assertEquals(framesBefore, frames.size)
        assertEquals(queued, persisted)
        assertEquals(
            listOf(
                SyncEngine.RunKeyExitPoint.GUARDED_RUN_ENTER,
                SyncEngine.RunKeyExitPoint.EXIT_ENTER,
                SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING,
                SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHED,
                SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
            ),
            exitTrace,
        )
        assertEquals(null to false, engine.consumeAndExecute(key))
        assertSame(receipt, receipt())
        assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
        assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.GUARDED_RUN_ENTER })
        assertEquals(queued, persisted)
        coVerify(exactly = 0) { pending.getByRelationId(1) }
        coVerify(exactly = 0) { pending.getPendingByRelationId(1) }
        coVerify(exactly = 0) { pending.markRunning(1) }
        coVerify(exactly = 0) { pending.markCompleted(1) }
        coVerify(exactly = 0) { pending.markFailed(1) }
        coVerify(exactly = 0) { pending.markCancelled(1) }
        coVerify(exactly = 0) { pending.resetRunningToPending(1) }
        coVerify(exactly = 0) { pending.deleteByRelationId(1) }
        coVerify(exactly = 0) { client.connect(any(), any()) }
    }
}

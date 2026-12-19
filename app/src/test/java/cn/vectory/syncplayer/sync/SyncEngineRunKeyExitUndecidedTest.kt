package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1 收尾断开规则·结论未定（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 两个处理器都没接住、管线也没交回 Boolean 时逸出 Error，紧急回执记 FAILED、沿用管线最近一次
 * 交付的计数，没有码补 UNKNOWN；已经生效的进度终态快照保持原样。
 */
class SyncEngineRunKeyExitUndecidedTest : SyncEngineRunKeyExitFixture() {

    @Test
    fun `error at the preflight failure snapshot publishes the delivered storage code`() = runTest(dispatcher) {
        val key = queueDownloadAndMirrorRemovalPlan()
        reportVolumeUnavailable()
        val boom = EngineBoom()
        // 预检已经交回计数；写 FAILED 快照时逸出，管线没有交回 Boolean。
        frameWriteFailsBefore(boom) { it.phase == SyncPhase.FAILED && !it.isRunning }

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(
            RunCounts(held = 1, notStarted = 1, code = SyncErrorCode.STORAGE_UNAVAILABLE),
            receipt.counts
        )
        assertTrue(receipt.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertNull(engine.activeRunKey(1))
    }

    @Test
    fun `error after the cancellation snapshot reports UNKNOWN and keeps CANCELLED progress`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } throws CancellationException("stop")
        val boom = EngineBoom()
        // CANCELLED 快照已经生效；随后的簿记逸出，引擎的 CE 处理器没有接住。
        frameWriteFailsAfter(boom) { it.phase == SyncPhase.CANCELLED }

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertEquals(SyncPhase.CANCELLED, engine.progress.value.phase)
        assertEquals(1L, engine.progress.value.relationId)
    }
}

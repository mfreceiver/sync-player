package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1 收尾断开规则·与后继运行的衔接（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 紧急收尾在引擎原来的 `storageOperationMutex` 之内完成；同一关系的后继 key 只能在锁外等，
 * 旧 key 的收尾全部结束后才轮到它——旧 key 写下的 FAILED 终态不会被后继之后再次改写。
 */
class SyncEngineRunKeyExitSuccessorTest : SyncEngineRunKeyExitFixture() {

    @Test
    fun `a dead key finishes its own exit before the successor waiting for the lock starts`() = runTest(dispatcher) {
        val deadKey = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } throws EngineBoom("lane")
        val diagBoom = EngineBoom("diag")
        debugLoggerThrows(onError = diagBoom)
        val gate = DaoGate()
        holdMarkCancelledAt(gate)
        val deadRun = async { escaped(deadKey) }

        // 紧急收尾停在最后一步（清行）：回执与进度终态已经落地，行还没清。
        val receiptAtDao = gate.awaitArrival()
        assertEquals(SyncRunOutcome.FAILED, receiptAtDao?.outcome)
        assertEquals(SyncErrorCode.UNKNOWN, receiptAtDao?.counts?.code)
        assertTrue(checkNotNull(receiptAtDao).reviewRequired)
        assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(listOf("RUNNING"), rowStatuses())
        assertEquals(
            listOf(
                SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
            ),
            emergencySteps(),
        )

        // 后继 key 在锁外等：它的入队与运行都还没有发生。
        coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } returns true
        val successor = async {
            val key = queueOneDownloadPlan()
            engine.consumeAndExecute(key).second
        }
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf("RUNNING"), rowStatuses())
        assertFalse("后继尚未开始", frames.last().isRunning)

        gate.open()

        assertEscaped(diagBoom, deadRun.await())
        assertTrue(successor.await())
        // 旧 key 的运行帧之后紧接它的终态帧：后继的任何帧（含它入队时的干跑帧）都排在这之后，
        // 旧 key 写下的 FAILED 此后没有被再次改写。
        val deadEnd = frames.indexOfFirst { it.phase == SyncPhase.FAILED }
        assertTrue(deadEnd >= 0)
        assertEquals(frames.indexOfFirst { it.isRunning } + 1, deadEnd)
        val successorFrames = frames.drop(deadEnd + 1)
        assertTrue(successorFrames.none { it.phase == SyncPhase.FAILED })
        assertEquals(SyncPhase.DOWNLOADING, successorFrames.first { it.isRunning }.phase)
        assertEquals(SyncPhase.COMPLETED, successorFrames.last().phase)
        assertFalse(successorFrames.last().isRunning)
        assertEquals(SyncRunOutcome.SUCCESS, receipt()?.outcome)
        assertTrue(persisted.isEmpty())
    }
}

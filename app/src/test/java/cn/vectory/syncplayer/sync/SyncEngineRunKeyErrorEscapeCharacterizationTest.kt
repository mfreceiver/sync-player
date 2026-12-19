package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1：RunKey 执行体逃出 `Error` 之后，由仍持锁的引擎收尾（`docs/specs/sync.md`「收尾断开规则」）。
 *
 * 对象：`SyncEngine.consumeAndExecute(key: RunKey)` 的主体只设了 `catch (e: CancellationException)` 与
 * `catch (e: Exception)`；`Error` 不属于这两类，由包住整个执行体的外层边界接住：同一个 `Error` 原样重抛，
 * 重抛之前补发本 key 的复核回执、把死运行留下的运行中进度写成 FAILED、按身份清掉接手的行。
 *
 * 用测试专用的 [EngineBoom]（生产代码不抛它）从三个位置抛出，逐项断言：
 *  - 对照：管线内部（run 级 `catch (e: Throwable)` 之内）——被兜底分支转译，不逃逸，行为不变；
 *  - 结果定下之后的行结清（`finalizeDecidedRun`）：已定业务结果与计数保留，回执要求复核；
 *  - 兜底分支自身的诊断（`finishFatal`）：未决运行补 FAILED／UNKNOWN；已发布的终态帧不被改写。
 *
 * 装配见 [SyncEngineRunKeyExitFixture]。
 */
class SyncEngineRunKeyErrorEscapeCharacterizationTest : SyncEngineRunKeyExitFixture() {

    /** 建连失败是终态码：这一轮以失败结束、不抛出，随后 finalizeDecidedRun(1, false)。 */
    private val connectDenied = SyncException(SyncErrorCode.ACCESS_DENIED, SyncOperation.CONNECT)

    // ---------------------------------------------------------------- 对照

    @Test
    fun `control - an Error thrown inside the pipeline is translated into a FAILED receipt and the rows are cleared`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            // 卷判定在管线 run 级 catch (e: Throwable) 之内（SyncDownloadPipeline.kt:210）。
            every { port.isExternalVolume(any()) } throws EngineBoom()
            DebugLogger.clear()

            val thrown = escaped(key)

            assertNull("不逃逸", thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
            assertFalse(receipt.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
            val errors = DebugLogger.snapshot().filter { it.level == DebugLogger.Level.ERROR }
            assertTrue(errors.toString(), errors.size == 1 && errors.single().message.contains("EngineBoom"))
        }

    // ------------------------------------------------- 结果定下之后的行结清

    @Test
    fun `Error escaping the row settle after a decided success rethrows with a review receipt and no rows`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val boom = EngineBoom()
            coEvery { pending.markCompleted(1) } throws boom

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
            assertEquals(RunCounts(done = 1), receipt.counts)
            assertTrue("补发的回执要求人工复核", receipt.reviewRequired)
            assertEquals("紧急分支按身份清掉了接手的行", emptyList<PendingSyncActionEntity>(), persisted)
            assertNull("finally 清掉了 runningKey", engine.activeRunKey(1))
            assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
        }

    @Test
    fun `Error escaping the row settle after a decided partial failure rethrows with the counts of a settled run`() =
        runTest(dispatcher) {
            // 对照：同样的建连失败、结清正常时的回执。
            val settledKey = queueOneDownloadPlan()
            coEvery { client.connect(any(), any()) } throws connectDenied
            assertFalse(engine.consumeAndExecute(settledKey).second)
            val settled = checkNotNull(receipt())
            assertEquals(SyncRunOutcome.PARTIAL_FAILED, settled.outcome)
            assertFalse(settled.reviewRequired)

            coEvery { client.connect(any(), any()) } returns Unit
            val key = queueOneDownloadPlan()
            // 建连失败是终态码：这一轮以失败结束、不抛出，随后 finalizeDecidedRun(1, false) 的清行抛错。
            val boom = EngineBoom()
            coEvery { client.connect(any(), any()) } throws connectDenied
            coEvery { pending.markFailed(1) } throws boom

            val thrown = escaped(key)

            assertEscaped(boom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
            assertEquals(1, receipt.counts.failed)
            assertEquals("完整的 counts 与 code 同正常结清的对照", settled.counts, receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            // 有任务失败的已决运行发布的是 PARTIAL_FAILED（SyncDownloadPipeline.kt:466），不是 FAILED。
            assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
        }

    @Test
    fun `a new key for the same relation runs to completion after the escape`() = runTest(dispatcher) {
        val stranded = queueOneDownloadPlan()
        coEvery { client.connect(any(), any()) } throws connectDenied
        coEvery { pending.markFailed(1) } throws EngineBoom()
        runCatching { engine.consumeAndExecute(stranded) }
        // 旧 key：复核回执已经补发，接手的行已清。
        val first = checkNotNull(receipt())
        assertEquals(stranded, first.key)
        assertTrue(first.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)

        // 用户重新扫描并确认：新 key 照常执行到底。
        coEvery { client.connect(any(), any()) } returns Unit
        stubSuccessfulDownload()
        val again = queueOneDownloadPlan()
        assertEquals(listOf("PENDING"), rowStatuses())
        forgetRecordedCalls()

        assertTrue(engine.consumeAndExecute(again).second)

        val receipt = checkNotNull(receipt())
        assertEquals(again, receipt.key)
        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertTrue("新运行正常结清", persisted.isEmpty())
        coVerify(exactly = 1) { client.downloadConfirmedTo("next.mp4", any(), any(), any()) }
    }

    @Test
    fun `the escaped key cannot be replayed or rejected afterwards and its receipt is kept`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { client.connect(any(), any()) } throws connectDenied
            coEvery { pending.markFailed(1) } throws EngineBoom()
            runCatching { engine.consumeAndExecute(key) }
            val first = checkNotNull(receipt())
            assertTrue(first.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            // 只保留桩、丢掉已记录的调用：下面的 0 次只数逃逸之后的那三个入口。
            clearMocks(client, pending, recordedCalls = true, answers = false)

            assertFalse("同一个 key 重放：直接返回 false", engine.consumeAndExecute(key).second)
            // SyncService 停止分支与 onTimeout 走的两个入口：key 已出队，都无事发生。
            engine.rejectQueuedRun(key, cancelled = true)
            engine.abandonPendingRun(key, cancelled = true)

            assertEquals("同一份回执保留", first, receipt())
            coVerify(exactly = 0) { pending.markRunning(1); pending.markCompleted(1) }
            coVerify(exactly = 0) { pending.markFailed(1); pending.markCancelled(1) }
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
            coVerify(exactly = 0) { client.connect(any(), any()) }
        }

    @Test
    fun `the legacy relation-only drain no longer sees the download after the emergency cleanup`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            coEvery { client.connect(any(), any()) } throws connectDenied
            coEvery { pending.markFailed(1) } throws EngineBoom()
            runCatching { engine.consumeAndExecute(key) }
            assertNotNull(receipt())

            // 生产没有接线这个 drain（SyncService.kt:77 传的是 consumeAndExecute = { null to false }）；只读 helper。
            assertNull(engine.consumePendingTask(1))
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNotNull(receipt())
        }

    // ------------------------------------------------------- 兜底分支自身

    @Test
    fun `Error escaping the fatal fallback before the FAILED publish rethrows with a FAILED progress and a receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            // 通道里的 Error 进 run 级兜底分支；兜底分支自己的诊断（FAILED 发布之前）再抛一次。
            coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } throws EngineBoom()
            val diagBoom = EngineBoom()
            debugLoggerThrows(onError = diagBoom)

            val thrown = escaped(key)

            assertEscaped(diagBoom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertEquals("死运行留下的运行中进度已写成 FAILED", SyncPhase.FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
            assertEquals(1L, engine.progress.value.relationId)
        }

    @Test
    fun `Error escaping the fatal fallback after the FAILED publish keeps the FAILED frame and adds the receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } throws EngineBoom()
            val bookkeepingBoom = EngineBoom()
            // 注入 Error：bestEffort（SyncDownloadPipeline.kt:377）对普通 Exception 只尝试 WARN 后继续，
            // CE 也原样重抛；本用例的日志后端正常返回，快照写入的普通故障会留在 bestEffort，注入 Error
            // 是为了命中引擎对 Error 的紧急收尾边界。
            coEvery { relations.updateLastSync(1, any()) } throws bookkeepingBoom

            val thrown = escaped(key)

            assertEscaped(bookkeepingBoom, thrown)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            assertEquals("先发布的 FAILED 终态帧保留", SyncPhase.FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
        }
}

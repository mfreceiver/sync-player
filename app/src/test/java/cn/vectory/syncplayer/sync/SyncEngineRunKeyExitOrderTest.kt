package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.repository.unwrapCoroutineRecovery
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Q1 收尾断开规则·三步的次序与各自尽力（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 回执先于行清理可观察；清行里的 CE／普通异常由既有 helper 内部处理，Error 逃出 helper 且不再尝试删行；
 * 一步逸出的异常按序挂到逃出异常的 suppressed（与它同对象的跳过），之后各步照走一次；逃出的始终是同一个对象。
 */
class SyncEngineRunKeyExitOrderTest : SyncEngineRunKeyExitFixture() {

    private class GatedRun(val cause: EngineBoom, val run: Deferred<Throwable?>, val receiptAtDao: SyncRunReceipt?)

    /** 下载成功、正常结清抛 Error；紧急清行的 DAO 调用挂到 [gate] 上，等到它进入闸门。 */
    private suspend fun TestScope.settleErrorWithGatedCleanup(gate: DaoGate): GatedRun {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        val cause = EngineBoom()
        coEvery { pending.markCompleted(1) } throws cause
        holdMarkCancelledAt(gate)
        val run = async { escaped(key) }
        return GatedRun(cause, run, gate.awaitArrival())
    }

    /** 下载成功、[escaping] 在正常结清时抛出，并在紧急收尾的指定步骤入口按 [Arm] 抛出。 */
    private suspend fun settleErrorWithFailingSteps(
        escaping: EngineBoom = EngineBoom(),
        vararg failures: Pair<SyncEngine.RunKeyExitPoint, Arm>,
    ): Pair<EngineBoom, Throwable?> {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { pending.markCompleted(1) } throws escaping
        throwAt(*failures)
        return escaping to escaped(key)
    }

    /** 运行体死在自己的 FAILED 帧之前（进度停在运行中），并在紧急收尾的指定步骤入口按 [Arm] 抛出。 */
    private suspend fun deadRunWithFailingSteps(
        vararg failures: Pair<SyncEngine.RunKeyExitPoint, Arm>,
    ): Pair<EngineBoom, Throwable?> {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } throws EngineBoom("lane")
        val escaping = EngineBoom("diag")
        debugLoggerThrows(onError = escaping)
        throwAt(*failures)
        return escaping to escaped(key)
    }

    // ------------------------------------------------------------ 回执先于紧急 DAO

    @Test
    fun `the emergency receipt is published before the emergency row cleanup`() = runTest(dispatcher) {
        val gate = DaoGate()
        val run = settleErrorWithGatedCleanup(gate)

        assertEquals(SyncRunOutcome.SUCCESS, run.receiptAtDao?.outcome)
        assertEquals(RunCounts(done = 1), run.receiptAtDao?.counts)
        assertTrue(checkNotNull(run.receiptAtDao).reviewRequired)
        assertEquals(listOf("RUNNING"), rowStatuses())

        gate.open()

        assertEscaped(run.cause, run.run.await())
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertNull(engine.activeRunKey(1))
        coVerify(exactly = 1) { pending.deleteByRelationId(1) }
    }

    // --------------------------------------------------- 紧急清行自身的三种失败

    @Test
    fun `a cancellation raised by the emergency row cleanup is handled inside the cleanup`() = runTest(dispatcher) {
        val gate = DaoGate(failWith = CancellationException("late"))
        val run = settleErrorWithGatedCleanup(gate)
        gate.open()

        assertEscaped(run.cause, run.run.await())
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertNull(engine.activeRunKey(1))
        coVerify(exactly = 1) { pending.deleteByRelationId(1) }
        assertEquals(0, run.cause.suppressed.size)
    }

    @Test
    fun `an ordinary exception raised by the emergency row cleanup is handled inside the cleanup`() =
        runTest(dispatcher) {
            val gate = DaoGate(failWith = IOException("late"))
            val run = settleErrorWithGatedCleanup(gate)
            gate.open()

            assertEscaped(run.cause, run.run.await())
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
            coVerify(exactly = 1) { pending.deleteByRelationId(1) }
            assertEquals(0, run.cause.suppressed.size)
        }

    @Test
    fun `an Error raised by the emergency row cleanup escapes the cleanup without a row delete`() =
        runTest(dispatcher) {
            val second = EngineBoom("second")
            val gate = DaoGate(failWith = second)
            val run = settleErrorWithGatedCleanup(gate)
            gate.open()

            assertEscaped(run.cause, run.run.await())
            assertEquals(listOf("RUNNING"), rowStatuses())
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
            // 清行在 NonCancellable 区间内：越界的异常被栈恢复套成同类型副本（见 [assertEscaped]），剥掉后比身份。
            assertEquals(
                listOf<Throwable>(second),
                run.cause.suppressed.toList().map { unwrapCoroutineRecovery(it) },
            )
            assertNull(engine.activeRunKey(1))
        }

    // ---------------------------------------------- 各步逸出：次序、次数、suppressed

    @Test
    fun `each emergency step is attempted once even when an earlier step escapes`() = runTest(dispatcher) {
        val lateCancel = CancellationException("late")
        val frameBoom = EngineBoom("frame")
        val rowsBoom = EngineBoom("rows")
        val (cause, thrown) = settleErrorWithFailingSteps(
            failures = arrayOf(
                SyncEngine.RunKeyExitPoint.EXIT_RECEIPT to Always(lateCancel),
                SyncEngine.RunKeyExitPoint.EXIT_PROGRESS to Always(frameBoom),
                SyncEngine.RunKeyExitPoint.EXIT_CLEANUP to Always(rowsBoom),
            ),
        )

        assertEscaped(cause, thrown)
        assertEquals(
            listOf(
                SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
            ),
            emergencySteps(),
        )
        assertEquals(listOf<Throwable>(lateCancel, frameBoom, rowsBoom), cause.suppressed.toList())
        assertNull(receipt())
        assertEquals(listOf("RUNNING"), rowStatuses())
        assertNull(engine.activeRunKey(1))
    }

    @Test
    fun `an emergency step rethrowing the escaping Error itself is skipped without self suppression`() =
        runTest(dispatcher) {
            val cause = EngineBoom()
            val thrown = settleErrorWithFailingSteps(
                escaping = cause,
                failures = arrayOf(SyncEngine.RunKeyExitPoint.EXIT_RECEIPT to Always(cause)),
            ).second

            assertEscaped(cause, thrown)
            assertEquals(3, emergencySteps().size)
            assertEquals(0, cause.suppressed.size)
            assertNull(receipt())
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        }

    @Test
    fun `a published emergency receipt survives failures of the progress and row steps`() = runTest(dispatcher) {
        val frameBoom = EngineBoom("frame")
        val rowsBoom = EngineBoom("rows")
        val (cause, thrown) = deadRunWithFailingSteps(
            SyncEngine.RunKeyExitPoint.EXIT_PROGRESS to Always(frameBoom),
            SyncEngine.RunKeyExitPoint.EXIT_CLEANUP to Always(rowsBoom),
        )

        assertEscaped(cause, thrown)
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(listOf<Throwable>(frameBoom, rowsBoom), cause.suppressed.toList())
        assertTrue("进度一步没走完：帧仍是运行中", engine.progress.value.isRunning)
        assertEquals(listOf("RUNNING"), rowStatuses())
    }

    @Test
    fun `each secondary failure of each emergency step is suppressed in order and the later steps still run`() =
        runTest(dispatcher) {
            val receiptStep = SyncEngine.RunKeyExitPoint.EXIT_RECEIPT
            val progressStep = SyncEngine.RunKeyExitPoint.EXIT_PROGRESS
            val cleanupStep = SyncEngine.RunKeyExitPoint.EXIT_CLEANUP
            val secondaries = listOf<Pair<String, (Error) -> Throwable>>(
                "a cancellation" to { CancellationException("late") },
                "an ordinary exception" to { IOException("late") },
                "another Error" to { EngineBoom("second") },
                "the escaping Error itself" to { it },
            )

            for (escapingStep in listOf(receiptStep, progressStep, cleanupStep)) {
                for ((secondaryName, secondary) in secondaries) {
                    // 运行体死在自己的 FAILED 帧之前：进度停在运行中，管线没有交回结果，行仍是 RUNNING。
                    val cause = EngineBoom("diag")
                    val key = queueOneDownloadPlan()
                    stubSuccessfulDownload()
                    coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } throws EngineBoom("lane")
                    debugLoggerThrows(onError = cause)
                    val later = secondary(cause)
                    throwAt(escapingStep to Always(later))
                    val stepsBefore = emergencySteps().size
                    val receiptsBefore = engine.runReceipts.value
                    val case = "$escapingStep escaping with $secondaryName"

                    val thrown = escaped(key)

                    assertEscaped(cause, thrown)
                    val steps = listOf(receiptStep, progressStep, cleanupStep)
                    assertEquals(case, steps, emergencySteps().drop(stepsBefore))
                    val suppressed = cause.suppressed.toList().map { unwrapCoroutineRecovery(it) }
                    val expectedSuppressed = if (later === cause) emptyList<Throwable>() else listOf(later)
                    assertEquals(case, expectedSuppressed, suppressed)
                    if (escapingStep == receiptStep) {
                        assertEquals("$case：没有补发回执", receiptsBefore, engine.runReceipts.value)
                    } else {
                        val receipt = checkNotNull(receipt()) { "$case：缺少补发回执" }
                        assertEquals(key, receipt.key)
                        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
                        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
                        assertTrue(receipt.reviewRequired)
                    }
                    assertEquals("$case：进度是否仍显示运行中", escapingStep == progressStep, engine.progress.value.isRunning)
                    val expectedRows = if (escapingStep == cleanupStep) listOf("RUNNING") else emptyList<String>()
                    assertEquals("$case：实存行", expectedRows, rowStatuses())
                    assertNull(engine.activeRunKey(1))
                }
            }
        }

    @Test
    fun `an Error at the entry of the emergency exit does not replace the escaping Error`() = runTest(dispatcher) {
        val cause = EngineBoom("original")
        val emergencyBoom = LinkageError("emergency-allocation")
        val (_, thrown) = settleErrorWithFailingSteps(
            escaping = cause,
            failures = arrayOf(SyncEngine.RunKeyExitPoint.EXIT_ENTER to Always(emergencyBoom)),
        )

        assertEscaped(cause, thrown)
        assertEquals(listOf<Throwable>(emergencyBoom), cause.suppressed.toList())
        assertEquals(emptyList<SyncEngine.RunKeyExitPoint>(), emergencySteps())
        assertNull(receipt())
        assertEquals(listOf("RUNNING"), rowStatuses())
        coVerify(exactly = 0) { pending.markCancelled(1) }
        coVerify(exactly = 0) { pending.deleteByRelationId(1) }
        assertNull(engine.activeRunKey(1))
    }

    @Test
    fun `an Error at guarded run entry followed by an Error at emergency entry preserves the first Error`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            val queued = persisted
            val progressBefore = engine.progress.value
            val framesBefore = frames.size
            forgetRecordedCalls()
            val first = LinkageError("guarded-run-allocation")
            val second = LinkageError("emergency-allocation")
            throwAt(
                SyncEngine.RunKeyExitPoint.GUARDED_RUN_ENTER to Once(first),
                SyncEngine.RunKeyExitPoint.EXIT_ENTER to Always(second),
            )

            val thrown = escaped(key)

            assertEscaped(first, thrown)
            assertEquals(listOf<Throwable>(second), first.suppressed.toList())
            assertEquals(
                listOf(
                    SyncEngine.RunKeyExitPoint.GUARDED_RUN_ENTER,
                    SyncEngine.RunKeyExitPoint.EXIT_ENTER,
                ),
                exitTrace,
            )
            assertEquals(emptyList<SyncEngine.RunKeyExitPoint>(), emergencySteps())
            assertNull(receipt())
            assertEquals(progressBefore, engine.progress.value)
            assertEquals(progressBefore.isRunning, engine.progress.value.isRunning)
            assertEquals(framesBefore, frames.size)
            assertEquals(queued, persisted)
            assertNull(engine.activeRunKey(1))
            assertEquals(null to false, engine.consumeAndExecute(key))
            assertNull(receipt())
            coVerify(exactly = 0) { pending.getByRelationId(1) }
            coVerify(exactly = 0) { pending.getPendingByRelationId(1) }
            coVerify(exactly = 0) { pending.markRunning(1) }
            coVerify(exactly = 0) { pending.markCompleted(1) }
            coVerify(exactly = 0) { pending.markFailed(1) }
            coVerify(exactly = 0) { pending.markCancelled(1) }
            coVerify(exactly = 0) { pending.resetRunningToPending(1) }
            coVerify(exactly = 0) { pending.deleteByRelationId(1) }
        }
}

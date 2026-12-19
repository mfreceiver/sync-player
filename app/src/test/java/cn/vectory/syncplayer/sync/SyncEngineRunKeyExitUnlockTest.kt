package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * Q1 第 3 轮修订·keyed 入口解锁唤醒失败时的异常胜者与对照（`docs/specs/sync.md`「待执行行的终态（RunKey 运行）」）：
 * - R1–R3：已进入紧急分支的 E1 在 `storageOperationMutex.unlock()` 抛 E2、裸 CE 或自身时，仍以同一 E1 离开，
 *   解锁次生失败按序挂在 suppressed 末尾（自抑制跳过）。
 * - K1、K3、K4：无等待者对照、普通 CE/异常在飞遇解锁失败、正常结果遇解锁失败，以及后继 key 正常获锁、
 *   已持锁时取消尚未获锁的 keyed 调用对照。
 */
class SyncEngineRunKeyExitUnlockTest : SyncEngineRunKeyExitFixture() {

    /**
     * 模拟 `Mutex.unlock()` 唤醒挂起等待者时的调度器失败：
     * `dispatch` 保存等待者任务、置一次性标记并抛错；随后库构造 `DispatchException` 格式化 dispatcher
     * 调用 `toString()`，此时直接抛出 [unlockFailure]，使 [unlockFailure] 原样离开 `Mutex.unlock()`。
     */
    private class FaultyWaiterDispatcher(
        private val unlockFailure: Throwable,
    ) : CoroutineDispatcher() {
        var dispatchCount: Int = 0
            private set
        private var diagnosticArmed: Boolean = false
        private var savedTask: Runnable? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount++
            savedTask = block
            diagnosticArmed = true
            throw CancellationException("waiter-dispatch-failed")
        }

        @Suppress("ExceptionRaisedInUnexpectedLocation")
        override fun toString(): String {
            if (diagnosticArmed) {
                diagnosticArmed = false
                throw unlockFailure
            }
            return "FaultyWaiterDispatcher"
        }

        fun runSavedOnce() {
            val task = savedTask ?: return
            savedTask = null
            task.run()
        }
    }

    /** 在 keyed 调用点内直接捕获异常并以值传出，避免测试 `await()` 栈恢复掩盖对象身份。 */
    private suspend fun captureEscape(key: RunKey): Throwable? =
        try {
            engine.consumeAndExecute(key)
            null
        } catch (
            @Suppress("TooGenericExceptionCaught") t: Throwable
        ) {
            t
        }

    /** 在 `dryRun(1)` 上以 `UNDISPATCHED` 启动一个挂在 `storageOperationMutex` 上的等待者。 */
    private fun TestScope.launchMutexWaiter(waiterDispatcher: CoroutineDispatcher): Job =
        launch(waiterDispatcher, start = CoroutineStart.UNDISPATCHED) {
            engine.dryRun(1)
        }

    private suspend fun TestScope.finishWaiter(
        waiterDispatcher: FaultyWaiterDispatcher,
        waiter: Job,
    ) {
        waiterDispatcher.runSavedOnce()
        runCurrent()
        waiter.join()
    }

    // --------------------------------------------------------- R1 · E1 + E2

    @Test
    fun `R1 - unlock throwing a second Error preserves the primary Error and attaches unlock failure`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e1 = EngineBoom("primary-e1")
            val e2 = EngineBoom("unlock-e2")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } throws e1
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            val receiptAtDao = checkNotNull(gate.awaitArrival())
            assertEquals(key, receiptAtDao.key)
            assertEquals(SyncRunOutcome.SUCCESS, receiptAtDao.outcome)
            assertEquals(RunCounts(done = 1), receiptAtDao.counts)
            assertTrue(receiptAtDao.reviewRequired)

            val faulty = FaultyWaiterDispatcher(e2)
            val waiter = launchMutexWaiter(faulty)
            assertEquals(0, faulty.dispatchCount)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(e1, escaped)
                assertEquals(1, e1.suppressed.size)
                assertSame(e2, e1.suppressed[0])
                assertEquals(1, faulty.dispatchCount)

                assertSame(receiptAtDao, receipt())
                assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
                assertEquals(
                    listOf(
                        SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                        SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                        SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
                    ),
                    emergencySteps(),
                )
                coVerify(exactly = 1) { pending.markCancelled(1) }
                coVerify(exactly = 1) { pending.deleteByRelationId(1) }
                assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
                assertNull(engine.activeRunKey(1))
            } finally {
                finishWaiter(faulty, waiter)
            }

            assertEquals(null to false, engine.consumeAndExecute(key))
            assertSame(receiptAtDao, receipt())
        }

    // --------------------------------------------------- R2 · 解锁抛裸 CE

    @Test
    fun `R2 - unlock throwing a bare CancellationException preserves the primary Error`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e1 = EngineBoom("primary-e1")
            val unlockCe = CancellationException("unlock-bare-ce")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } throws e1
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            val receiptAtDao = checkNotNull(gate.awaitArrival())

            val faulty = FaultyWaiterDispatcher(unlockCe)
            val waiter = launchMutexWaiter(faulty)
            assertEquals(0, faulty.dispatchCount)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(e1, escaped)
                assertEquals(1, e1.suppressed.size)
                assertSame(unlockCe, e1.suppressed[0])
                assertSame(receiptAtDao, receipt())
                assertEquals(SyncRunOutcome.SUCCESS, receipt()?.outcome)
                assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
                assertEquals(
                    listOf(
                        SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                        SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                        SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
                    ),
                    emergencySteps(),
                )
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    // ------------------------------------------- R3 · 诊断次序与自抑制

    @Test
    fun `R3 - unlock failure is appended after pre-existing and step suppressed diagnostics with cause preserved`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val rootCause = IllegalArgumentException("root-cause")
            val preExisting = IllegalStateException("pre-existing")
            val e1 = EngineBoom("primary-e1").apply {
                initCause(rootCause)
                addSuppressed(preExisting)
            }
            val progressErr = EngineBoom("progress-p")
            val e2 = EngineBoom("unlock-e2")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } throws e1
            throwOnceAt(SyncEngine.RunKeyExitPoint.EXIT_PROGRESS, progressErr)
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(e2)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(e1, escaped)
                assertSame(rootCause, e1.cause)
                assertEquals(3, e1.suppressed.size)
                assertSame(preExisting, e1.suppressed[0])
                assertSame(progressErr, e1.suppressed[1])
                assertSame(e2, e1.suppressed[2])
                coVerify(exactly = 1) { pending.markCancelled(1) }
                coVerify(exactly = 1) { pending.deleteByRelationId(1) }
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    @Test
    fun `R3 control - unlock throwing the same Error instance skips self-suppression`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e1 = EngineBoom("primary-e1")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } throws e1
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(e1)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(e1, escaped)
                assertEquals(0, e1.suppressed.size)
                coVerify(exactly = 1) { pending.markCancelled(1) }
                coVerify(exactly = 1) { pending.deleteByRelationId(1) }
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    // --------------------------------------------------- K1 · 无等待者

    @Test
    fun `K1 - without a waiter the primary Error escapes with empty suppressed and lock becomes available`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e1 = EngineBoom("primary-e1")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } throws e1
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            val receiptAtDao = checkNotNull(gate.awaitArrival())
            gate.open()

            val escaped = run.await()
            assertSame(e1, escaped)
            assertEquals(0, e1.suppressed.size)
            assertSame(receiptAtDao, receipt())
            assertEquals(SyncRunOutcome.SUCCESS, receiptAtDao.outcome)
            assertEquals(RunCounts(done = 1), receiptAtDao.counts)
            assertTrue(receiptAtDao.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))

            assertTrue(engine.storageOperationMutex.tryLock())
            engine.storageOperationMutex.unlock()
        }

    // -------------------------------------- K3 · 普通 CE / 异常遇解锁故障

    @Test
    fun `K3 - ordinary CancellationException in flight yields to unlock failure without suppression`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            val originalCe = CancellationException("ordinary-ce")
            val unlockU = EngineBoom("unlock-u")
            val gate = DaoGate()
            coEvery { port.usableSpace(any()) } throws originalCe
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(unlockU)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(unlockU, escaped)
                assertEquals(0, originalCe.suppressed.size)
                assertEquals(0, unlockU.suppressed.size)
                assertEquals(SyncRunOutcome.CANCELLED, receipt()?.outcome)
                assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
                assertTrue(emergencySteps().isEmpty())
                assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
                assertNull(engine.activeRunKey(1))
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    @Test
    fun `K3 - ordinary SyncException in flight yields to unlock failure without suppression`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            val originalEx = SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD)
            val unlockU = EngineBoom("unlock-u")
            val gate = DaoGate()
            coEvery { port.usableSpace(any()) } throws originalEx
            holdMarkCancelledAt(gate)

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(unlockU)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(unlockU, escaped)
                assertEquals(0, originalEx.suppressed.size)
                assertEquals(0, unlockU.suppressed.size)
                val delivered = checkNotNull(receipt())
                assertEquals(SyncRunOutcome.FAILED, delivered.outcome)
                assertEquals(SyncErrorCode.STORAGE_IO_TRANSIENT, delivered.counts.code)
                assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
                assertTrue(emergencySteps().isEmpty())
                assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
                assertNull(engine.activeRunKey(1))
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    // ----------------------------------------- K4 · 正常结果遇解锁故障

    @Test
    fun `K4 - normal result propagates unlock Error while keeping published success receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e2 = EngineBoom("unlock-e2")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } coAnswers {
                gate.arrive(receipt())
                persisted = persisted.withStatus("RUNNING", "COMPLETED")
            }

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(e2)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(e2, escaped)
                val delivered = checkNotNull(receipt())
                assertEquals(key, delivered.key)
                assertEquals(SyncRunOutcome.SUCCESS, delivered.outcome)
                assertEquals(RunCounts(done = 1), delivered.counts)
                assertFalse(delivered.reviewRequired)
                assertEquals(1, exitTrace.count { it == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING })
                assertTrue(emergencySteps().isEmpty())
                assertNull(engine.activeRunKey(1))
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    @Test
    fun `K4 - normal result propagates bare unlock CancellationException while keeping published success receipt`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val unlockCe = CancellationException("unlock-ce")
            val gate = DaoGate()
            coEvery { pending.markCompleted(1) } coAnswers {
                gate.arrive(receipt())
                persisted = persisted.withStatus("RUNNING", "COMPLETED")
            }

            val run = async { captureEscape(key) }
            gate.awaitArrival()

            val faulty = FaultyWaiterDispatcher(unlockCe)
            val waiter = launchMutexWaiter(faulty)

            try {
                gate.open()
                val escaped = run.await()

                assertSame(unlockCe, escaped)
                val delivered = checkNotNull(receipt())
                assertEquals(key, delivered.key)
                assertEquals(SyncRunOutcome.SUCCESS, delivered.outcome)
                assertFalse(delivered.reviewRequired)
                assertTrue(emergencySteps().isEmpty())
                assertNull(engine.activeRunKey(1))
            } finally {
                finishWaiter(faulty, waiter)
            }
        }

    @Test
    fun `K4 control - healthy unlock returns the original task and true`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()

            val (task, success) = engine.consumeAndExecute(key)

            assertNotNull(task)
            assertTrue(success)
            assertEquals(SyncRunOutcome.SUCCESS, receipt()?.outcome)
            assertNull(engine.activeRunKey(1))
        }

    // ----------------------------------------- 后继 key 与未获锁取消对照

    @Test
    fun `control - successor key acquires lock normally after primary Error exits`() =
        runTest(dispatcher) {
            val firstKey = queueOneDownloadPlan()
            stubSuccessfulDownload()
            val e1 = EngineBoom("first-e1")
            coEvery { pending.markCompleted(1) } throws e1

            val escaped = captureEscape(firstKey)
            assertSame(e1, escaped)
            assertNull(engine.activeRunKey(1))

            coEvery { pending.markCompleted(1) } coAnswers {
                persisted = persisted.withStatus("RUNNING", "COMPLETED")
            }
            val secondKey = queueOneDownloadPlan()
            val (task, success) = engine.consumeAndExecute(secondKey)

            assertNotNull(task)
            assertTrue(success)
            assertEquals(secondKey, receipt()?.key)
            assertEquals(SyncRunOutcome.SUCCESS, receipt()?.outcome)
            assertFalse(checkNotNull(receipt()).reviewRequired)
        }

    @Test
    fun `control - cancelling a keyed call before it acquires the mutex leaves lock and queue intact`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()

            engine.storageOperationMutex.lock()
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                engine.consumeAndExecute(key)
            }
            waiter.cancel()
            runCurrent()
            waiter.join()

            assertFalse(engine.storageOperationMutex.tryLock())
            assertEquals(key, engine.activeRunKey(1))
            assertNull(receipt())

            engine.storageOperationMutex.unlock()

            val (task, success) = engine.consumeAndExecute(key)
            assertNotNull(task)
            assertTrue(success)
            assertEquals(key, receipt()?.key)
            assertEquals(SyncRunOutcome.SUCCESS, receipt()?.outcome)
        }
}

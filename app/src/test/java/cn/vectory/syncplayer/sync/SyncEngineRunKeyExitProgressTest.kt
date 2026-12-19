package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Q1 收尾断开规则·进度终态（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 运行体因 Error 退栈、进度停在它自己发布的运行中帧上时，紧急收尾把这一帧改成 FAILED／isRunning=false；
 * 已经是终态的帧、不是本轮发布的帧都不改写。
 */
class SyncEngineRunKeyExitProgressTest : SyncEngineRunKeyExitFixture() {

    /** 一次运行体：[cause] 是最终逃出的 Error，[escaped] 是 `consumeAndExecute` 交回的异常。 */
    private class DeadRun(val cause: EngineBoom, val escaped: Throwable?)

    /** 通道里的 Error 进兜底分支，兜底分支死在它自己的 FAILED 帧之前：进度停在运行中。 */
    private suspend fun deadRunStillShownAsRunning(): DeadRun {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } throws EngineBoom("lane")
        val cause = EngineBoom("diag")
        debugLoggerThrows(onError = cause)
        return DeadRun(cause, escaped(key))
    }

    @Test
    fun `a dead run still shown as running is rewritten to FAILED`() = runTest(dispatcher) {
        val run = deadRunStillShownAsRunning()

        assertEscaped(run.cause, run.escaped)
        assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1L, engine.progress.value.relationId)
        val receipt = checkNotNull(receipt())
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
        assertTrue(receipt.reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
    }

    @Test
    fun `a progress that already reached a terminal frame is written only once`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } throws EngineBoom("lane")
        val bookkeepingBoom = EngineBoom("bookkeeping")
        // 兜底分支已发布 FAILED 帧，随后的 lastSync 簿记逸出 Error。
        coEvery { relations.updateLastSync(1, any()) } throws bookkeepingBoom

        val thrown = escaped(key)

        assertEscaped(bookkeepingBoom, thrown)
        assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1, frames.count { it.phase == SyncPhase.FAILED && !it.isRunning })
        assertEquals(SyncRunOutcome.FAILED, receipt()?.outcome)
        assertTrue(checkNotNull(receipt()).reviewRequired)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
    }

    @Test
    fun `a run that never published its running frame leaves the previous progress untouched`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        engine.progressPublisher.value = SyncProgress(
            isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 1, totalFiles = 9
        )
        val before = engine.progress.value
        val written = frames.size
        val boom = EngineBoom()
        coEvery { pending.getByRelationId(1) } throws boom

        val thrown = escaped(key)

        assertEscaped(boom, thrown)
        assertSame(before, engine.progress.value)
        assertEquals(written, frames.size)
        assertEquals(SyncRunOutcome.FAILED, receipt()?.outcome)
    }

    @Test
    fun `a dead run whose start frame notification threw Error is rewritten to FAILED`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        stubSuccessfulDownload()
        engine.progressPublisher.frameWriteProbe = null
        val fault = LinkageError("collector-dispatch")
        val faultDispatcher = OneShotNotificationFaultDispatcher(fault)
        val collector = CoroutineScope(faultDispatcher).launch(
            context = faultDispatcher,
            start = CoroutineStart.UNDISPATCHED,
        ) {
            engine.progress.collect { }
        }
        try {
            val thrown = escaped(key)

            assertEscaped(fault, thrown)
            assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
            assertEquals(1L, engine.progress.value.relationId)
            val receipt = checkNotNull(receipt())
            assertEquals(key, receipt.key)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN), receipt.counts)
            assertTrue(receipt.reviewRequired)
            assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
            assertNull(engine.activeRunKey(1))
        } finally {
            faultDispatcher.disarm()
            collector.cancel()
        }
    }

    @Test
    fun `the publisher never holds RunKeyExitRecord during a run, after completion, or after reset`() =
        runTest(dispatcher) {
            val key = queueOneDownloadPlan()
            stubSuccessfulDownload()
            var ownerDuringRun: Any? = null
            coEvery { client.downloadConfirmedTo(any(), any(), any(), any()) } coAnswers {
                ownerDuringRun = registeredRunOwner(engine.progressPublisher)
                true
            }

            val (_, success) = engine.consumeAndExecute(key)

            assertTrue(success)
            assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
            val activeOwner = assertNotNullAndReturn(ownerDuringRun)
            assertSame("运行期间发布器只持有专用身份标记", Any::class.java, activeOwner.javaClass)
            assertNull(registeredRunOwner(engine.progressPublisher))

            engine.resetProgress()
            assertEquals(SyncPhase.IDLE, engine.progress.value.phase)
            assertNull(registeredRunOwner(engine.progressPublisher))
        }

    private fun assertNotNullAndReturn(value: Any?): Any {
        assertNotNull(value)
        return checkNotNull(value)
    }

    private fun registeredRunOwner(publisher: SyncProgressPublisher): Any? {
        val field = SyncProgressPublisher::class.java.getDeclaredField("runOwner").apply { isAccessible = true }
        val holder = field.get(publisher) ?: return null
        val ownerField = holder.javaClass.getDeclaredField("owner").apply { isAccessible = true }
        return ownerField.get(holder)
    }

    private class OneShotNotificationFaultDispatcher(
        private val fault: Error,
    ) : CoroutineDispatcher() {
        private val armed = AtomicBoolean(true)
        private val firing = AtomicBoolean(false)

        fun disarm() {
            armed.set(false)
            firing.set(false)
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (armed.compareAndSet(true, false)) {
                firing.set(true)
                error("one-shot dispatch")
            }
            block.run()
        }

        @Suppress("ExceptionRaisedInUnexpectedLocation")
        override fun toString(): String {
            if (firing.compareAndSet(true, false)) throw fault
            return "OneShotNotificationFaultDispatcher"
        }
    }
}

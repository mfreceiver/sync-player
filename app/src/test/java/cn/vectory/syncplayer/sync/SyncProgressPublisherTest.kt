package cn.vectory.syncplayer.sync

import app.cash.turbine.test
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncFailureItem
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * AND-013: 完成事件（completeDownload/markDeleted/beginDownload）走 500ms 节流；
 * phase 变化与终态强制立即 flush，终态 completedFiles 计数精确。
 *
 * 用 unconfined collector 捕捉 StateFlow 每一次 conflated 发射（与 Turbine 等价），
 * 时钟注入 fake，虚拟推进节流窗口。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncProgressPublisherTest {

    private fun publisher(clock: () -> Long) = SyncProgressPublisher(currentTimeMs = clock)

    @Test
    fun `download frames reuse completed path snapshot until it changes`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }
        repeat(10_000) { sut.markDeleted("f$it") }
        clock += 600L
        sut.beginDownload("active", "a.mp4", 100L, 0L, 100L, 0, 1)
        val first = sut.progress.value.completedPaths
        assertEquals(10_000, first.size)
        clock += 600L
        sut.beginDownload("other", "b.mp4", 100L, 0L, 100L, 0, 1)
        assertSame(first, sut.progress.value.completedPaths)
        sut.markDeleted("new")
        clock += 600L
        sut.beginDownload("third", "c.mp4", 100L, 0L, 100L, 0, 1)
        assertEquals(10_001, sut.progress.value.completedPaths.size)
        assertEquals(10_000, first.size)
    }

    @Test
    fun `completion burst within throttle window emits at most 2 intermediates then flushes on phase change`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        val received = mutableListOf<cn.vectory.syncplayer.data.model.SyncProgress>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.progress.collect { received += it }
        }

        // 100ms 内 50 次完成事件
        repeat(50) { i ->
            clock += 2L // 全程 <500ms 窗口
            sut.completeDownload("f$i", transferredSoFar = 0L, totalDownloadBytes = 0L, completedFiles = i + 1, totalFiles = 50)
        }

        // 中间 emission ≤2（首帧 leading publish + conflation 余量）
        val intermediates = received.count { it.completedFiles in 1..49 }
        assertTrue("intermediate emissions=${intermediates}", intermediates <= 2)
        // 终值尚未刷出（脏状态等待 flush）
        assertTrue(received.last().completedFiles < 50)

        // 推进节流窗口后，phase 变化（DOWNLOADING→DELETING）强制 flush
        clock += 600L
        sut.value = sut.value.copy(phase = SyncPhase.DELETING)

        assertEquals(50, sut.progress.value.completedFiles)
        assertEquals(50, received.last().completedFiles)
        assertEquals(50, sut.progress.value.completedPaths.size)
        assertEquals(SyncPhase.DELETING, received.last().phase)
        collector.cancel()
    }

    @Test
    fun `terminal state forces immediate flush within throttle window`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        val received = mutableListOf<cn.vectory.syncplayer.data.model.SyncProgress>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.progress.collect { received += it }
        }

        repeat(10) { i ->
            clock += 5L
            sut.completeDownload("f$i", 0L, 0L, i + 1, 10)
        }
        // 仍在 500ms 窗口内（距上次 publish 仅 ~50ms）即写终态
        clock += 50L
        sut.value = sut.value.copy(phase = SyncPhase.COMPLETED, isRunning = false)

        // 终态 emission 无条件：completedFiles 精确
        assertEquals(10, sut.progress.value.completedFiles)
        assertEquals(1, received.count { it.completedFiles == 10 && it.phase == SyncPhase.COMPLETED })
        assertEquals(10, sut.progress.value.completedPaths.size)
        collector.cancel()
    }

    @Test
    fun `markDeleted defers path publication and flushes on phase change`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        val received = mutableListOf<cn.vectory.syncplayer.data.model.SyncProgress>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.progress.collect { received += it }
        }

        repeat(5) { i ->
            clock += 2L
            sut.markDeleted("d$i")
        }
        // 窗口内：路径集不逐条发布
        assertTrue(received.count { it.completedPaths.isNotEmpty() } <= 1)

        clock += 600L
        sut.value = sut.value.copy(phase = SyncPhase.COMPLETED, isRunning = false)

        assertEquals(setOf("d0", "d1", "d2", "d3", "d4"), sut.progress.value.completedPaths)
        collector.cancel()
    }

    /**
     * 下载页运行的 DELETE_LOCAL 阶段（`SyncEngine.removeMirrorCopies`）只调用 `markDeleted`，
     * 没有 `beginDelete`/`endDelete` 的计数来源：仅路径集变脏的发布必须让 `completedFiles`
     * 跟上已完成路径数，否则卡片在整个删除阶段停在 0。
     */
    @Test
    fun `path-only publications keep completedFiles in step with completed paths`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        sut.startRun(
            owner = Any(),
            frame = SyncProgress(isRunning = true, phase = SyncPhase.DELETING, totalFiles = 3)
        )
        clock += 600L
        sut.markDeleted("gone-a.mp4")
        clock += 600L
        sut.markDeleted("gone-b.mp4")

        assertEquals(2, sut.progress.value.completedFiles)
        assertEquals(setOf("gone-a.mp4", "gone-b.mp4"), sut.progress.value.completedPaths)
        assertEquals(3, sut.progress.value.totalFiles)
        assertEquals(SyncPhase.DELETING, sut.progress.value.phase)
    }

    @Test
    fun `single completion then terminal state keeps exact counters`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        sut.completeDownload("only.mp4", 100L, 1000L, completedFiles = 1, totalFiles = 1)
        clock += 10L
        sut.value = sut.value.copy(phase = SyncPhase.COMPLETED, isRunning = false, completedFiles = 1)

        assertEquals(1, sut.progress.value.completedFiles)
        assertEquals(1, sut.progress.value.totalFiles)
        assertEquals(setOf("only.mp4"), sut.progress.value.completedPaths)
    }

    @Test
    fun `progress publication retains speed measurement`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }
        sut.value = sut.value.copy(
            isRunning = true,
            phase = SyncPhase.DOWNLOADING,
            startTimeMs = clock
        )

        clock += 2_000L
        sut.reportDownloadProgress(
            relativePath = "video.mp4",
            fileName = "video.mp4",
            transferred = 1_000L,
            total = 1_000L,
            fileTotalBytes = 1_000L,
            transferredSoFar = 0L,
            totalDownloadBytes = 1_000L,
            completedFiles = 0,
            totalFiles = 1
        )

        assertEquals(500L, sut.progress.value.speedBytesPerSec)
    }

    /**
     * BUG-008 生产者契约（计划 §BUG-008.3 #1）：终态写入方必须使用 `value.copy(...)`，
     * 仅显式修改 phase/isRunning 等归属字段；计数器/字节/完成路径来自 flush 后的当前值，
     * 由 applyRequestedChanges 合并保留。本测试锁定该契约（非红测试，防未来退化）。
     */
    @Test
    fun `copy-based terminal CANCELLED write preserves flushed counters and completedPaths`() = runTest {
        var clock = 1_000L
        val sut = publisher { clock }

        sut.beginSyncRun()
        sut.beginDownload(
            relativePath = "f0",
            fileName = "f0",
            totalBytes = 10_000L,
            transferredSoFar = 0L,
            totalDownloadBytes = 10_000L,
            completedFiles = 0,
            totalFiles = 10
        )
        clock += 600L // 推进节流窗口，确保完成事件真实发布
        sut.completeDownload(
            relativePath = "f0",
            transferredSoFar = 10_000L,
            totalDownloadBytes = 10_000L,
            completedFiles = 1,
            totalFiles = 10
        )

        // 生产者侧的合法终态写入形态：仅 copy 改 phase/isRunning
        sut.value = sut.value.copy(isRunning = false, phase = SyncPhase.CANCELLED)

        assertEquals(SyncPhase.CANCELLED, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
        assertEquals(10, sut.progress.value.totalFiles)
        assertEquals(1, sut.progress.value.completedFiles)
        assertEquals(10_000L, sut.progress.value.transferredBytes)
        assertEquals(10_000L, sut.progress.value.totalBytes)
        assertEquals(setOf("f0"), sut.progress.value.completedPaths)
    }

    @Test
    fun `reset rejected when sync is running, accepted when idle or finished`() = runTest {
        val sut = publisher { 1_000L }

        sut.value = sut.value.copy(isRunning = true, phase = SyncPhase.DOWNLOADING)
        assertTrue(sut.progress.value.isRunning)

        // reset must be a no-op while running
        sut.reset()
        assertTrue("reset rejected while isRunning", sut.progress.value.isRunning)

        // finish sync run
        sut.value = sut.value.copy(isRunning = false, phase = SyncPhase.COMPLETED)
        assertFalse(sut.progress.value.isRunning)
        assertEquals(SyncPhase.COMPLETED, sut.progress.value.phase)

        // reset succeeds when not running
        sut.reset()
        assertEquals(SyncPhase.IDLE, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
    }

    private fun runningFrame(relationId: Long = 1) = SyncProgress(
        isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = relationId, totalFiles = 1
    )

    /**
     * 收尾断开规则（`docs/specs/sync.md`「待执行行的终态」）：运行体因 Error 退栈后，只有发布过当前
     * 运行中帧的那一轮能把它改成终态，且保留已经发布的完成计数；同关系的旧轮、没发布过运行帧的轮、
     * 已终态的帧都保持原值。
     */
    @Test
    fun `a dead key only terminates its own running frame`() = runTest {
        val sut = publisher { 1_000L }
        val dead = Any()
        val stale = Any()

        // 尚未发布运行帧：没有可终结的帧
        assertFalse(sut.terminateDeadRun(dead, relationId = 1))

        sut.startRun(stale, runningFrame())
        // 另一轮（哪怕随后也会发布自己的帧）与关系不符的调用都不能改写它
        assertFalse(sut.terminateDeadRun(dead, relationId = 1))
        assertFalse(sut.terminateDeadRun(stale, relationId = 2))
        assertTrue(sut.progress.value.isRunning)

        sut.startRun(dead, runningFrame())
        sut.completeDownload("f0", transferredSoFar = 10L, totalDownloadBytes = 10L, completedFiles = 1, totalFiles = 1)
        assertTrue(sut.terminateDeadRun(dead, relationId = 1))
        assertEquals(SyncPhase.FAILED, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
        assertEquals(1, sut.progress.value.completedFiles)
        assertEquals(setOf("f0"), sut.progress.value.completedPaths)

        // 已终结：自己再调、同关系的旧轮再调，都不改写
        assertFalse(sut.terminateDeadRun(dead, relationId = 1))
        assertFalse(sut.terminateDeadRun(stale, relationId = 1))
        assertEquals(SyncPhase.FAILED, sut.progress.value.phase)
    }

    @Test
    fun `finishClaimedRun terminates matching running frame with requested phase and preserves counters`() = runTest {
        val sut = publisher { 1_000L }
        val owner = Any()
        val other = Any()
        sut.startRun(
            owner,
            SyncProgress(
                isRunning = true, phase = SyncPhase.DELETING, relationId = 1L,
                totalFiles = 3, stageTotalFiles = 1,
            ),
        )
        sut.markDeleted("trash1.mp4")
        sut.finishDelete(completedFiles = 1, failedFiles = 0, uncertainFiles = 0, totalFiles = 3) { base ->
            base.copy(isRunning = true, phase = SyncPhase.DELETING, relationId = 1L)
        }

        // 错误 owner 或错误 relationId 不得改写
        assertFalse(sut.finishClaimedRun(other, relationId = 1L, phase = SyncPhase.CANCELLED))
        assertFalse(sut.finishClaimedRun(owner, relationId = 2L, phase = SyncPhase.CANCELLED))
        assertTrue(sut.progress.value.isRunning)

        // 匹配 owner 与 relationId → 终结并保留已完成计数与路径
        assertTrue(sut.finishClaimedRun(owner, relationId = 1L, phase = SyncPhase.CANCELLED))
        assertEquals(SyncPhase.CANCELLED, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
        assertEquals(1, sut.progress.value.completedFiles)
        assertEquals(3, sut.progress.value.totalFiles)
        assertEquals(setOf("trash1.mp4"), sut.progress.value.completedPaths)

        // 已终结后再次调用返回 false 且不覆写终态
        assertFalse(sut.finishClaimedRun(owner, relationId = 1L, phase = SyncPhase.FAILED))
        assertEquals(SyncPhase.CANCELLED, sut.progress.value.phase)
    }

    @Test
    fun `startRun keeps the claim when the frame took effect but the write did not return`() = runTest {
        val sut = publisher { 1_000L }
        val owner = Any()
        val boom = IllegalArgumentException("observer")
        var firstWrite = true
        sut.frameWriteProbe = { point, _ ->
            // 只有 startRun 的那一帧在生效之后抛错；之后终结它的写入照常。
            if (point == SyncProgressPublisher.FrameWritePoint.AFTER_WRITE && firstWrite) {
                firstWrite = false
                throw boom
            }
        }

        val thrown = runCatching { sut.startRun(owner, runningFrame()) }.exceptionOrNull()

        assertSame(boom, thrown)
        assertTrue("帧已经生效", sut.progress.value.isRunning)
        assertTrue(sut.terminateDeadRun(owner, relationId = 1))
        assertEquals(SyncPhase.FAILED, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
    }

    @Test
    fun `startRun claims nothing when the frame was not written`() = runTest {
        val sut = publisher { 1_000L }
        val owner = Any()
        val boom = IllegalArgumentException("write")
        sut.frameWriteProbe = { point, _ ->
            if (point == SyncProgressPublisher.FrameWritePoint.BEFORE_WRITE) throw boom
        }

        val thrown = runCatching { sut.startRun(owner, runningFrame()) }.exceptionOrNull()

        assertSame(boom, thrown)
        assertFalse(sut.progress.value.isRunning)
        assertFalse(sut.terminateDeadRun(owner, relationId = 1))
    }

    @Test
    fun `startRun keeps the claim when the frame took effect and collector notification throws Error`() {
        val sut = publisher { 1_000L }
        val owner = Any()
        val fault = LinkageError("collector-dispatch")
        val faultDispatcher = OneShotNotificationFaultDispatcher(fault)
        val collector = CoroutineScope(faultDispatcher).launch(
            context = faultDispatcher,
            start = CoroutineStart.UNDISPATCHED,
        ) {
            sut.progress.collect { }
        }
        try {
            val thrown = runCatching { sut.startRun(owner, runningFrame()) }.exceptionOrNull()

            assertSame(fault, thrown)
            assertEquals(SyncPhase.DOWNLOADING, sut.progress.value.phase)
            assertTrue("帧已写入 StateFlow", sut.progress.value.isRunning)
            assertTrue(sut.terminateDeadRun(owner, relationId = 1))
            assertEquals(SyncPhase.FAILED, sut.progress.value.phase)
            assertFalse(sut.progress.value.isRunning)
        } finally {
            faultDispatcher.disarm()
            collector.cancel()
        }
    }

    @Test
    fun `terminal frame and reset release the registered run owner`() {
        val sut = publisher { 1_000L }
        val owner = Any()

        sut.startRun(owner, runningFrame())
        assertSame(owner, registeredRunOwner(sut))

        sut.value = sut.value.copy(phase = SyncPhase.DELETING)
        assertSame(owner, registeredRunOwner(sut))

        sut.reset()
        assertSame("运行中 reset 被拒绝，持有者不变", owner, registeredRunOwner(sut))

        sut.value = sut.value.copy(phase = SyncPhase.COMPLETED, isRunning = false)
        assertNull(registeredRunOwner(sut))

        sut.reset()
        assertEquals(SyncPhase.IDLE, sut.progress.value.phase)
        assertNull(registeredRunOwner(sut))
    }

    @Test
    fun `delete progress tracks activeDeletes, caps failures at 200, and resets on beginSyncRun`() = runTest {
        var now = 1_000L
        val sut = publisher { now }
        sut.beginSyncRun()
        sut.value = SyncProgress(
            isRunning = true,
            phase = SyncPhase.DELETING,
            totalFiles = 3,
            stageTotalFiles = 3,
        )

        sut.beginDelete("dir/a.mp4", "a.mp4", completedFiles = 0, totalFiles = 3)
        assertTrue("within 500ms window, beginDelete is throttled", sut.progress.value.activeDeletes.isEmpty())

        now += 600L
        sut.beginDelete("dir/b.mp4", "b.mp4", completedFiles = 0, totalFiles = 3)
        assertEquals(listOf("a.mp4", "b.mp4"), sut.progress.value.activeDeletes)
        assertEquals("a.mp4", sut.progress.value.currentFileName)

        repeat(SyncProgressPublisher.MAX_UI_FAILURE_DETAILS + 15) { i ->
            sut.recordFailure(SyncFailureItem("f$i.mp4", SyncErrorCode.TIMEOUT, SyncActionType.DELETE_BOTH))
        }
        assertEquals(SyncProgressPublisher.MAX_UI_FAILURE_DETAILS, sut.failuresSnapshot().size)

        now += 600L
        sut.endDelete("dir/a.mp4", completedFiles = 1, failedFiles = 1, uncertainFiles = 0, totalFiles = 3)
        assertEquals(listOf("b.mp4"), sut.progress.value.activeDeletes)
        assertEquals(1, sut.progress.value.stageCompletedFiles)
        assertEquals(3, sut.progress.value.stageTotalFiles)
        assertEquals(SyncProgressPublisher.MAX_UI_FAILURE_DETAILS, sut.progress.value.failures.size)

        // Phase change via copy preserves pending flushed delete fields and updates requested fields
        sut.value = sut.value.copy(phase = SyncPhase.PARTIAL_FAILED, isRunning = false, activeDeletes = emptyList())
        assertEquals(SyncPhase.PARTIAL_FAILED, sut.progress.value.phase)
        assertTrue(sut.progress.value.activeDeletes.isEmpty())
        assertEquals(1, sut.progress.value.stageCompletedFiles)
        assertEquals(SyncProgressPublisher.MAX_UI_FAILURE_DETAILS, sut.progress.value.failures.size)

        // beginSyncRun clears activeDeletes and failures
        sut.beginSyncRun()
        assertTrue(sut.failuresSnapshot().isEmpty())
    }

    @Test
    fun `late endDelete never regresses completedFiles or terminal count`() {
        var now = 1_000L
        val sut = publisher { now }
        sut.beginSyncRun()
        sut.value = SyncProgress(isRunning = true, phase = SyncPhase.DELETING, totalFiles = 2, stageTotalFiles = 2)

        now += 600L
        sut.beginDelete("a.mp4", "a.mp4", completedFiles = 0, totalFiles = 2)
        sut.beginDelete("b.mp4", "b.mp4", completedFiles = 0, totalFiles = 2)
        now += 600L
        // 先发布 completed=2，再收到迟到的 endDelete(1)
        sut.endDelete("b.mp4", completedFiles = 2, failedFiles = 0, uncertainFiles = 0, totalFiles = 2)
        assertEquals(2, sut.progress.value.completedFiles)
        assertEquals(2, sut.progress.value.stageCompletedFiles)

        sut.endDelete("a.mp4", completedFiles = 1, failedFiles = 0, uncertainFiles = 0, totalFiles = 2)
        // 即使经由基线相等的终态 copy，applyRequestedChanges 单调归并也保住 2 不回退到 1
        val baseline = sut.value
        sut.value = baseline.copy(phase = SyncPhase.COMPLETED, isRunning = false, completedFiles = 2)
        assertEquals(2, sut.progress.value.completedFiles)
        assertEquals(2, sut.progress.value.stageCompletedFiles)

        // 新一轮经由权威路径 finishDelete，终态计数同样不得回退且活跃集合清空
        sut.beginSyncRun()
        sut.value = SyncProgress(isRunning = true, phase = SyncPhase.DELETING, totalFiles = 2, stageTotalFiles = 2)
        now += 600L
        sut.beginDelete("a.mp4", "a.mp4", completedFiles = 0, totalFiles = 2)
        sut.beginDelete("b.mp4", "b.mp4", completedFiles = 0, totalFiles = 2)
        now += 600L
        sut.endDelete("b.mp4", completedFiles = 2, failedFiles = 0, uncertainFiles = 0, totalFiles = 2)
        sut.endDelete("a.mp4", completedFiles = 1, failedFiles = 0, uncertainFiles = 0, totalFiles = 2)
        sut.finishDelete(completedFiles = 2, failedFiles = 0, uncertainFiles = 0, totalFiles = 2) { base ->
            base.copy(phase = SyncPhase.COMPLETED)
        }
        assertEquals(SyncPhase.COMPLETED, sut.progress.value.phase)
        assertEquals(2, sut.progress.value.completedFiles)
        assertEquals(2, sut.progress.value.stageCompletedFiles)
        assertTrue(sut.progress.value.activeDeletes.isEmpty())
        assertFalse(sut.progress.value.isRunning)
    }

    @Test
    fun `finishDelete clears activeDeletes even when baseline activeDeletes was empty`() {
        var now = 1_000L
        val sut = publisher { now }
        sut.beginSyncRun()
        sut.value = SyncProgress(isRunning = true, phase = SyncPhase.DELETING, totalFiles = 2, stageTotalFiles = 2)

        // 节流窗口内登记活跃删除：已发布基线的 activeDeletes 仍为空，但内部映射非空
        sut.beginDelete("a.mp4", "a.mp4", completedFiles = 0, totalFiles = 2)
        assertTrue(sut.progress.value.activeDeletes.isEmpty())

        sut.finishDelete(completedFiles = 0, failedFiles = 0, uncertainFiles = 0, totalFiles = 2) { base ->
            base.copy(phase = SyncPhase.CANCELLED)
        }
        assertEquals(SyncPhase.CANCELLED, sut.progress.value.phase)
        assertFalse(sut.progress.value.isRunning)
        assertTrue(sut.progress.value.activeDeletes.isEmpty())

        // 后续推进窗口写相位不会复活已清空的活跃删除项
        now += 600L
        sut.value = sut.value.copy(phase = SyncPhase.IDLE)
        assertTrue(sut.progress.value.activeDeletes.isEmpty())
    }

    @Test
    fun `concurrent dirty download and delete states both publish without dropping fields`() = runTest {
        var now = 1_000L
        val sut = publisher { now }
        sut.beginSyncRun()
        sut.value = SyncProgress(isRunning = true, phase = SyncPhase.DOWNLOADING, totalFiles = 5, stageTotalFiles = 5)

        // 同一节流窗口内同时产生下载与删除脏状态
        sut.beginDownload(
            relativePath = "dl.mp4",
            fileName = "dl.mp4",
            totalBytes = 100L,
            transferredSoFar = 40L,
            totalDownloadBytes = 200L,
            completedFiles = 1,
            totalFiles = 5,
        )
        sut.beginDelete("del.mp4", "del.mp4", completedFiles = 2, totalFiles = 5)

        // 到点触发一次发布（通过下载回调），两类脏字段都必须完整发布
        now += 600L
        sut.reportDownloadProgress(
            relativePath = "dl.mp4",
            fileName = "dl.mp4",
            transferred = 50L,
            total = 100L,
            fileTotalBytes = 100L,
            transferredSoFar = 40L,
            totalDownloadBytes = 200L,
            completedFiles = 1,
            totalFiles = 5,
        )

        val published = sut.progress.value
        assertEquals(listOf("dl.mp4"), published.activeDownloads.map { it.fileName })
        assertEquals(90L, published.transferredBytes)
        assertEquals(200L, published.totalBytes)
        assertEquals(listOf("del.mp4"), published.activeDeletes)
        assertEquals(2, published.completedFiles)
        assertEquals(2, published.stageCompletedFiles)
        assertEquals(5, published.stageTotalFiles)
    }

    @Test
    fun `etaSeconds prefers downloadStartTimeMs over startTimeMs`() {
        val now = System.currentTimeMillis()
        val p = SyncProgress(
            isRunning = true,
            phase = SyncPhase.DOWNLOADING,
            totalBytes = 10_000L,
            transferredBytes = 5_000L,
            speedBytesPerSec = 0L,
            startTimeMs = now - 100_000L,
            downloadStartTimeMs = now - 5_000L,
        )
        val eta = p.etaSeconds
        assertTrue("eta should reflect 5s download window, got $eta", eta in 3L..8L)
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

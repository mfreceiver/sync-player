package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Q1 出口边界的端到端对照（`docs/specs/sync.md`「收尾断开规则」）。
 *
 * 把真实的 [SyncPreviewViewModel]、真实的 [SyncEngine] 与真实的 [SyncServiceDrainCoordinator] 接在一起，
 * 只用替身顶替 Android Service 壳（`startForegroundService` / `stopSelf`）与存储、远端端口：让运行中的同步
 * 抛一个测试专用的 [EngineBoom]（生产代码不抛它），固定出口边界交付之后页面与服务各自停在哪里。
 * 逃逸点取 [SyncEngineRunKeyErrorEscapeCharacterizationTest] 证实会逃逸的两处（结果定下之后的行结清、
 * 兜底分支自身的诊断），取消场景另加 CE 处理器的清行。
 *
 * 页面只按 key 等回执：复核回执到了就进 ReviewRequired，不再依赖服务的存活；服务侧与
 * [SyncServiceDrainCoordinatorErrorEscapeCharacterizationTest] 的对照一致——吸收、上报一次、照常停服。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRunKeyErrorEscapeEndToEndCharacterizationTest {

    private companion object {
        // 与生产 SyncService 常量同步：NO_TASK=500
        const val NO_TASK_DELAY_MS = 500L
        const val ONE_HOUR_MS = 60 * 60 * 1000L
    }

    /** 测试专用 Error：只用来模拟越过 `catch (e: Exception)` 的 Throwable。 */
    private class EngineBoom : Error("q1-escape")

    private val repository = mockk<VideoRepository>()
    private val playback = mockk<PlaybackRepository>()
    private val relations = mockk<SyncRelationRepository>(relaxed = true)
    private val sources = mockk<SyncSourceRepository>()
    private val logs = mockk<SyncLogRepository>(relaxed = true)
    private val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    private val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
    private val paths = StoragePaths(mockk(relaxed = true))
    private val context = mockk<Context>(relaxed = true)
    private val port = mockk<SyncStoragePort>()
    private val dispatcher = StandardTestDispatcher()
    private val pending = mockk<PendingSyncActionDao>(relaxed = true)
    private var persisted = emptyList<PendingSyncActionEntity>()
    private var nextRowId = 0L
    private val engine = SyncEngine(
        sources, relations, repository, playback, logs, mockk(), mockk(),
        pending, factory, paths, context, dispatcher, port,
    )

    // 服务替身的状态。
    private lateinit var coordinator: SyncServiceDrainCoordinator
    private val startedKeys = mutableListOf<RunKey>()
    private val consumedKeys = mutableListOf<RunKey>()
    private val stopRequests = mutableListOf<RunKey>()
    private val armed = mutableListOf<Pair<Long, Long>>()
    private val passFailures = mutableListOf<Exception>()
    private var escaped: Throwable? = null
    private var eligibleStops = 0
    private var loggerMocked = false

    @Before
    fun setUp() {
        // 合并扫描（阶段 2）每次 dry run 都读回收站集合；严格 mock 必须显式桩空。
        coEvery { playback.getTrashed() } returns emptyList()
        val relation = SyncRelation(id = 1, name = "r", syncSourceId = 2, remotePath = "/", localBasePath = "")
        val source = SyncSource(
            id = 2, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p"
        )
        coEvery { relations.getById(1) } returns relation
        coEvery { sources.getById(2) } returns source
        coEvery { sources.getByIdWithRevision(2) } coAnswers { source to "revision" }
        coEvery { pending.replaceForRelation(1, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { row -> row.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1) } coAnswers { persisted = emptyList() }
        coEvery { pending.getPendingByRelationId(1) } coAnswers { persisted.filter { row -> row.status == "PENDING" } }
        coEvery { pending.markRunning(1) } coAnswers { persisted = persisted.withStatus("PENDING", "RUNNING") }
        coEvery { pending.resetRunningToPending(1) } coAnswers {
            persisted = persisted.withStatus("RUNNING", "PENDING")
        }
        coEvery { pending.markCancelled(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "CANCELLED") }
        coEvery { pending.markCompleted(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "COMPLETED") }
        coEvery { pending.markFailed(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "FAILED") }
        // 一次真实 dry run 的远端与卷：一个待下载文件。本地库里这个文件恒不存在。
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        coEvery { repository.getBySyncRelationId(any()) } returns emptyList()
        coEvery { client.listFiles("/") } returns listOf(remote)
        coEvery { repository.getByRelativePathAndRelationId(remote.path, any()) } returns null
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns "dataset"
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } returns false
        mockkObject(SyncService.Companion)
    }

    @After
    fun tearDown() {
        unmockkObject(SyncService.Companion)
        if (loggerMocked) {
            unmockkObject(DebugLogger)
            loggerMocked = false
        }
    }

    /** 页面 Main 域 + 服务替身；调用方在 finally 里 `Dispatchers.resetMain()`。 */
    private fun TestScope.startApp() {
        val scheduler = testScheduler
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        wireServiceStandIn(
            scope = backgroundScope + StandardTestDispatcher(scheduler),
            scheduler = scheduler,
        )
    }

    /**
     * 服务替身：真实协调器 + 真实引擎，接线与 SyncService.kt:75-114 同构，IO 域是同一虚拟时钟上的
     * 另一个 dispatcher。`SyncService.stop` 的处理照 SyncService.onStartCommand（:128-138）：
     * key 已不是活跃 key 时不交给协调器。
     */
    private fun wireServiceStandIn(scope: CoroutineScope, scheduler: TestCoroutineScheduler) {
        val io = StandardTestDispatcher(scheduler, name = "io")
        coordinator = SyncServiceDrainCoordinator(
            scope = scope,
            consumeAndExecute = { null to false },
            consumeRun = { key ->
                withContext(io) {
                    consumedKeys.add(key)
                    try {
                        engine.consumeAndExecute(key)
                    } catch (t: Throwable) {
                        escaped = t
                        throw t
                    }
                }
            },
            cancelQueuedRun = { key -> withContext(io) { engine.abandonPendingRun(key, cancelled = true) } },
            cancelStop = {},
            armStop = { delayMs, token -> armed.add(delayMs to token) },
            onEligibleStop = { eligibleStops++ },
            onForcedStop = { error("FORCED 停服不在本场景内") },
            stopDelayForPass = { hadTask -> if (hadTask) null else NO_TASK_DELAY_MS },
            onPassFailed = { _, e -> passFailures.add(e) },
        )
        every { SyncService.start(any(), any()) } answers {
            val key = secondArg<RunKey>()
            startedKeys.add(key)
            coordinator.onSyncRequested(key)
        }
        every { SyncService.stop(any(), any()) } answers {
            val key = secondArg<RunKey>()
            stopRequests.add(key)
            if (engine.activeRunKey(key.relationId) == key) coordinator.onCancelRequested(key)
        }
    }

    private fun createVm(relationId: Long = 1L): SyncPreviewViewModel = SyncPreviewViewModel(
        syncEngine = engine,
        syncRelationRepository = relations,
        context = context,
        savedStateHandle = SavedStateHandle(
            mapOf("relationId" to relationId, "initialTab" to "download"),
        ),
    )

    /** 打开页面并扫出那个待下载文件。 */
    private fun TestScope.openReadyPage(): SyncPreviewViewModel {
        val vm = createVm()
        vm.loadPreview()
        runCurrent()
        assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Ready)
        return vm
    }

    /** 让这一轮在下载成功、结果已定之后于行结清处抛 Error（`pending.markCompleted`）。 */
    private fun armEscapeAtRowSettle() {
        stubSuccessfulDownload()
        coEvery { pending.markCompleted(1) } throws EngineBoom()
    }

    /** 把这一轮唯一的下载挂在闸门上：到达之后、放行之前取消就是在这里交到运行上的。 */
    private fun holdDownloadAt(reached: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) {
        stubSuccessfulDownload()
        coEvery { client.downloadConfirmedTo("next.mp4", RemoteDownloadVersion(20, 1000), any(), any()) } coAnswers {
            reached.complete(Unit)
            release.await()
            true
        }
    }

    /** 让 DAO 的 `markCancelled` 只失败一次：第一次抛 [boom]，之后恢复成普通桩。 */
    private fun markCancelledFailsOnce(boom: Throwable) {
        var armed = true
        coEvery { pending.markCancelled(1) } coAnswers {
            if (armed) {
                armed = false
                throw boom
            }
            persisted = persisted.withStatus("RUNNING", "CANCELLED")
        }
    }

    /** 服务侧的共同断言：Error 从引擎原样交回，协调器吸收并上报一次，按无任务路径武装停服；引擎已释放 key。 */
    private fun assertServiceAbsorbedTheEscape() {
        assertTrue(escaped.toString(), escaped is EngineBoom)
        assertEquals(1, startedKeys.size)
        assertEquals(startedKeys, consumedKeys)
        val failure = passFailures.single() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, failure.code)
        assertEquals(SyncOperation.SCAN, failure.operation)
        assertSame(escaped, failure.cause)
        assertEquals(listOf(NO_TASK_DELAY_MS), armed.map { it.first })
        assertNull(engine.activeRunKey(1))
    }

    /** 服务侧停服到期（生产：stopForeground + stopSelfResult）。 */
    private fun assertServiceStopsWhenEligible() {
        coordinator.stopTimerFired(armed.single().second)
        assertEquals(1, eligibleStops)
    }

    private fun assertPageInReview(vm: SyncPreviewViewModel) {
        assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.ReviewRequired)
        assertFalse(vm.isSyncing.value)
        assertFalse("复核不是运行终态", vm.isFinished.value)
        assertNull(vm.error.value)
    }

    /** 页面停在复核态：服务停服与时间流逝都不改变它。 */
    private fun TestScope.assertPageSettlesInReview(vm: SyncPreviewViewModel) {
        assertServiceStopsWhenEligible()
        advanceTimeBy(ONE_HOUR_MS)
        runCurrent()
        assertPageInReview(vm)
    }

    @Test
    fun `the page reaches ReviewRequired with a SUCCESS review receipt after the success cleanup escapes`() =
        runTest(dispatcher) {
            startApp()
            try {
                val vm = openReadyPage()
                armEscapeAtRowSettle()

                vm.startSync()
                runCurrent()

                assertServiceAbsorbedTheEscape()
                val key = startedKeys.single()
                val receipt = checkNotNull(engine.runReceipts.value[1])
                assertEquals(key, receipt.key)
                assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
                assertTrue(receipt.reviewRequired)
                assertEquals(RunCounts(done = 1), receipt.counts)
                // 成功收尾的进度帧早已发布，回执与它并存；行由出口边界补清。
                assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
                assertFalse(engine.progress.value.isRunning)
                assertTrue(persisted.toString(), persisted.isEmpty())
                assertPageInReview(vm)

                assertPageSettlesInReview(vm)
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `a stop delivered to a live run reaches ReviewRequired when the cancellation cleanup escapes`() =
        runTest(dispatcher) {
            startApp()
            try {
                val vm = openReadyPage()
                val downloadReached = CompletableDeferred<Unit>()
                holdDownloadAt(downloadReached, CompletableDeferred())
                val cleanupBoom = EngineBoom()
                markCancelledFailsOnce(cleanupBoom)

                vm.startSync()
                runCurrent()
                val key = startedKeys.single()
                // 运行已接手：引擎持有 key，下载挂在闸门上。
                assertEquals(key, engine.activeRunKey(1))
                assertTrue(downloadReached.isCompleted)
                assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Running)

                vm.cancelSync()
                assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Cancelling)
                assertTrue(vm.isSyncing.value)
                assertEquals(listOf(key), stopRequests)
                runCurrent()

                // pass 以清行抛出的 Error 收场（不是取消），协调器照常吸收上报。
                assertServiceAbsorbedTheEscape()
                assertSame(cleanupBoom, escaped)
                val receipt = checkNotNull(engine.runReceipts.value[1])
                assertEquals(key, receipt.key)
                assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
                assertTrue(receipt.reviewRequired)
                assertEquals(0, receipt.counts.done)
                assertEquals(SyncPhase.CANCELLED, engine.progress.value.phase)
                assertFalse(engine.progress.value.isRunning)
                assertTrue(persisted.toString(), persisted.isEmpty())
                assertPageInReview(vm)

                // 复核之后重复点击不再发停止请求。
                vm.cancelSync()
                assertEquals(listOf(key), stopRequests)
                assertPageSettlesInReview(vm)
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `a fresh run confirmed from a reopened page completes normally after the review`() =
        runTest(dispatcher) {
            startApp()
            try {
                val first = openReadyPage()
                armEscapeAtRowSettle()
                first.startSync()
                runCurrent()

                assertServiceAbsorbedTheEscape()
                assertPageInReview(first)
                assertTrue(persisted.isEmpty())

                // 复核后离页（ViewModel 销毁）再进来：行已清，重新扫描照常得到 Ready。
                first.viewModelScope.cancel()
                val reopened = createVm()
                assertTrue(reopened.state.value.toString(), reopened.state.value is SyncPreviewState.Idle)
                reopened.loadPreview()
                runCurrent()
                assertTrue(reopened.state.value.toString(), reopened.state.value is SyncPreviewState.Ready)
                assertTrue(persisted.isEmpty())

                coEvery { pending.markCompleted(1) } answers {
                    persisted = persisted.withStatus("RUNNING", "COMPLETED")
                }
                reopened.startSync()
                runCurrent()

                assertEquals(2, startedKeys.size)
                assertNotEquals(startedKeys[0], startedKeys[1])
                assertEquals(startedKeys, consumedKeys)
                assertEquals(1, passFailures.size)
                val receipt = checkNotNull(engine.runReceipts.value[1])
                assertEquals(startedKeys[1], receipt.key)
                assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
                assertFalse(receipt.reviewRequired)
                assertTrue(persisted.isEmpty())
                assertTrue(reopened.state.value.toString(), reopened.state.value is SyncPreviewState.Finished)
                assertFalse(reopened.isSyncing.value)
                assertTrue(reopened.isFinished.value)
                // 两次：逃逸的那一趟文件已经落盘（只是行没结清），重开后的新运行又下载了一遍——替身里的
                // getByRelativePathAndRelationId 恒返回 null，重新扫描仍把这个文件算作待下载。
                coVerify(exactly = 2) { client.downloadConfirmedTo("next.mp4", any(), any(), any()) }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `a dead run whose FAILED publish never happened leaves the page in ReviewRequired and the engine idle`() =
        runTest(dispatcher) {
            startApp()
            try {
                val vm = openReadyPage()
                // 通道里的 Error 进 run 级兜底分支；兜底分支自己的诊断（FAILED 发布之前）再抛一次。
                stubSuccessfulDownload()
                coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } throws EngineBoom()
                val diagBoom = EngineBoom()
                mockkObject(DebugLogger)
                loggerMocked = true
                every { DebugLogger.e(any(), any()) } throws diagBoom

                vm.startSync()
                runCurrent()

                assertServiceAbsorbedTheEscape()
                assertSame(diagBoom, escaped)
                val key = startedKeys.single()
                val receipt = checkNotNull(engine.runReceipts.value[1])
                assertEquals(key, receipt.key)
                assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
                assertTrue(receipt.reviewRequired)
                assertTrue(persisted.isEmpty())
                assertFalse("死运行必须收成终态", engine.progress.value.isRunning)
                assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
                assertPageInReview(vm)

                // 离开再进来：新页面不再重连到一次已经不存在的运行，可以扫描。
                vm.viewModelScope.cancel()
                val reopened = createVm()
                assertTrue(reopened.state.value.toString(), reopened.state.value is SyncPreviewState.Idle)
                reopened.loadPreview()
                runCurrent()
                assertTrue(reopened.state.value.toString(), reopened.state.value is SyncPreviewState.Ready)
                assertNull(reopened.error.value)

                // 残留的进度不再是「运行中」：另一个关系的页面照常扫描（SyncPreviewViewModel.kt:423 不再拒绝）。
                coEvery { relations.getById(3) } returns SyncRelation(
                    id = 3, name = "other", syncSourceId = 2, remotePath = "/", localBasePath = ""
                )
                val other = createVm(relationId = 3)
                other.loadPreview()
                runCurrent()
                assertTrue(other.state.value.toString(), other.state.value is SyncPreviewState.Ready)
                assertFalse(other.toDownload.value.isEmpty())
                assertNull(other.error.value)
                // 真实进入扫描：首次打开、重开重扫、关系 3 各一次。
                coVerify(exactly = 3) { client.listFiles("/") }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** 无法被协程栈恢复复制的测试 Error，用于跨协调器 `withContext`/`await` 边界直接比对对象身份。 */
    private class NonCopyableBoom(val tag: Int) : Error("r4-$tag")

    /** 模拟真实解锁唤醒等待者时从 `toString()` 抛出预建 [unlockFailure]。 */
    private class UnlockFaultyDispatcher(
        private val unlockFailure: Throwable,
    ) : CoroutineDispatcher() {
        private var diagnosticArmed: Boolean = false
        private var savedTask: Runnable? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            savedTask = block
            diagnosticArmed = true
            throw CancellationException("r4-waiter-dispatch-failed")
        }

        @Suppress("ExceptionRaisedInUnexpectedLocation")
        override fun toString(): String {
            if (diagnosticArmed) {
                diagnosticArmed = false
                throw unlockFailure
            }
            return "UnlockFaultyDispatcher"
        }

        fun runSavedOnce() {
            val task = savedTask ?: return
            savedTask = null
            task.run()
        }
    }

    @Test
    fun `R4 - real coordinator pass receives primary Error as cause when unlock throws a second Error`() =
        runTest(dispatcher) {
            startApp()
            val e1 = NonCopyableBoom(1)
            val e2 = NonCopyableBoom(2)
            val faulty = UnlockFaultyDispatcher(e2)
            var waiter: kotlinx.coroutines.Job? = null
            try {
                val vm = openReadyPage()
                stubSuccessfulDownload()
                coEvery { pending.markCompleted(1) } throws e1
                val reached = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                coEvery { pending.markCancelled(1) } coAnswers {
                    reached.complete(Unit)
                    release.await()
                    persisted = persisted.withStatus("RUNNING", "CANCELLED")
                }

                vm.startSync()
                runCurrent()
                assertTrue(reached.isCompleted)

                waiter = launch(faulty, start = CoroutineStart.UNDISPATCHED) {
                    engine.dryRun(1)
                }

                release.complete(Unit)
                runCurrent()

                assertSame(e1, escaped)
                assertEquals(1, startedKeys.size)
                assertEquals(startedKeys, consumedKeys)
                assertEquals(1, passFailures.size)
                val failure = passFailures.single() as SyncException
                assertEquals(SyncErrorCode.UNKNOWN, failure.code)
                assertEquals(SyncOperation.SCAN, failure.operation)
                assertSame(e1, failure.cause)
                assertEquals(1, e1.suppressed.size)
                assertSame(e2, e1.suppressed[0])

                val key = startedKeys.single()
                val receipt = checkNotNull(engine.runReceipts.value[1])
                assertEquals(key, receipt.key)
                assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
                assertTrue(receipt.reviewRequired)
                assertEquals(RunCounts(done = 1), receipt.counts)
                assertNull(engine.activeRunKey(1))
                assertPageInReview(vm)
                assertEquals(listOf(NO_TASK_DELAY_MS), armed.map { it.first })
                assertPageSettlesInReview(vm)
            } finally {
                faulty.runSavedOnce()
                runCurrent()
                waiter?.join()
                Dispatchers.resetMain()
            }
        }

    private fun List<PendingSyncActionEntity>.withStatus(from: String, to: String) =
        map { row -> if (row.status == from) row.copy(status = to) else row }

    /** Stubs the one download of the plan so that it succeeds end to end. */
    private fun stubSuccessfulDownload() {
        coEvery { repository.upsert(any()) } returns 20L
        val attempt = SyncWriteAttempt(SyncStorageRef(20, "internal", plainSize = 20), "attempt")
        coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } returns attempt
        coEvery { port.openWriteSink(attempt) } answers { java.io.ByteArrayOutputStream() }
        coEvery { client.downloadConfirmedTo("next.mp4", RemoteDownloadVersion(20, 1000), any(), any()) } returns true
        coEvery { port.finalize(attempt) } returns true
        coEvery { port.verifyReadable(attempt) } returns Unit
        coEvery { port.updateSyncStorageMetadata(attempt, null, 20, 1000, any()) } returns 1
    }
}

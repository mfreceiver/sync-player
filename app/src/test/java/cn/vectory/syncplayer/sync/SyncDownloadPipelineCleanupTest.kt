package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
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
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 下载 lane 的收尾边界（CleanupBoundary）：lane 退出时的 close、失败动作的丢弃断开，都不遮蔽正在
 * 传播的异常，也不对同一个 client 释放两次。
 *
 * 生产客户端的 `close()` 直接委托 `disconnect()`（SftpFileClient / SmbFileClient）。凡是在意「同一实例
 * 只释放一次」的用例都照此接线（`close` → `disconnect`），直接数 `disconnect` 的调用次数。
 *
 * 夹具：
 *  - 单 lane 用例走外部卷（lanes = 1），管线与其存储端口共用测试调度器——确定性的；
 *  - 多 lane 用例走内部卷（lanes = MAX_CONCURRENCY）：第一个文件进第一条 lane，第二个文件进第二条 lane，
 *    后者停在 downloadTo 里等取消，并记下它被取消时拿到的异常。
 *
 * 断言的是异常身份 / suppressed 层级、结果码与计数、client 调用次数、WARN 条数与级别；不断言用户文案。
 */
class SyncDownloadPipelineCleanupTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val storagePaths = mockk<StoragePaths>()
    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
    private val context = mockk<android.content.Context>(relaxed = true)
    private val videoMetadataExtractor = mockk<VideoMetadataExtractor>(relaxed = true)
    private val imageMetadataExtractor = mockk<ImageMetadataExtractor>(relaxed = true)
    private val deleteExecutor = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, SyncProgressPublisher(),
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository)
    )

    private fun dlAction(name: String) = SyncAction(SyncActionType.DOWNLOAD, name, 1000L, 0L)

    /** 关系 / 源 / 本地路径与成功写路径（占位行 → finalize → 列提交）。 */
    private fun stubDownloadRun() {
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncSourceRepository.getById(10L) } returns SyncSource(
            id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
            username = "u", password = "p"
        )
        every { storagePaths.toLocalRelativePath(any(), any()) } answers {
            val base = firstArg<String>()
            val rel = secondArg<String>()
            if (base.isNotEmpty()) "$base/$rel" else rel
        }
        every { store.usableSpace() } returns Long.MAX_VALUE
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns null
        coEvery { store.openWriteSink(any(), any()) } returns mockk<OutputStream>(relaxed = true)
        coEvery { store.finalize(any()) } returns true
        coEvery { videoRepository.updateSyncMetadata(any(), any(), any(), any()) } returns 1
    }

    /** 登记唯一的 lane client（所有 lane 复用同一个 mock），downloadTo 成功；供用例覆写。 */
    private fun stubSingleClient(): RemoteFileClient {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.downloadTo(any(), any(), any()) } returns true
        return client
    }

    /** 照生产客户端接线：close() 直接委托 disconnect()。 */
    private fun closeDelegatesToDisconnect(client: RemoteFileClient) {
        coEvery { client.close() } coAnswers { client.disconnect() }
    }

    /** 外部卷：runVolume 只开 1 条 lane。 */
    private class SingleLanePort(base: SyncStoragePort) : SyncStoragePort by base {
        override fun isExternalVolume(volumeId: String) = true
    }

    /** 一轮下载的可观测结果：逃出管线的异常（null = 正常返回）、进度终态、RunCounts、lastSync 写入。 */
    private class RunObservation(val result: Boolean, val escaped: Throwable?, val progress: SyncProgress) {
        var counts: List<RunCounts> = emptyList()
        var lastSyncAttempts: List<SyncOutcome> = emptyList()
    }

    /** 管线与其存储端口共用测试调度器；[singleLane] 为 true 时走外部卷（lanes = 1）。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.lanePipeline(publisher: SyncProgressPublisher, singleLane: Boolean): SyncDownloadPipeline {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lanes = LegacySyncStoragePort(storeLazy, videoRepository, ioDispatcher = dispatcher)
        val port = if (singleLane) SingleLanePort(lanes) else lanes
        return SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            ioDispatcher = dispatcher, storagePort = port
        )
    }

    /** 跑一轮下载，记下逃出 `executeSyncLocked` 的异常、进度终态、RunCounts 与 lastSync 写入。 */
    private suspend fun TestScope.runCapturing(
        pipeline: SyncDownloadPipeline,
        publisher: SyncProgressPublisher,
        vararg files: String,
    ): RunObservation {
        val counts = mutableListOf<RunCounts>()
        val lastSyncAttempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            lastSyncAttempts.add(secondArg())
        }
        val outcome = runCatching {
            pipeline.executeSyncLocked(
                1L, files.map(::dlAction), emptyList(), publishCounts = { counts.add(it) }
            )
        }
        val (result, escaped) = outcome.fold({ it to null }, { false to it })
        return RunObservation(result, escaped, publisher.value).also {
            it.counts = counts.toList()
            it.lastSyncAttempts = lastSyncAttempts.toList()
        }
    }

    /** 单 lane 上跑一轮（每个用例一轮）。 */
    private suspend fun TestScope.runOnSingleLane(vararg files: String): RunObservation {
        val publisher = SyncProgressPublisher()
        return runCapturing(lanePipeline(publisher, singleLane = true), publisher, *files)
    }

    /** 多 lane 上跑一轮（每个用例一轮）。 */
    private suspend fun TestScope.runOnLanePair(vararg files: String): RunObservation {
        val publisher = SyncProgressPublisher()
        return runCapturing(lanePipeline(publisher, singleLane = false), publisher, *files)
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private fun causeChain(error: Throwable): List<Throwable> =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.toList()

    /**
     * 在 lane 协程内调用：记下该协程完成时的原因。Error 经既有 finishFatal 收敛成 FAILED / UNKNOWN，
     * 回执里看不到它的身份——逃出 lane 的异常身份（含 suppressed）只能从协程完成原因观察。
     */
    private suspend fun recordLaneCompletion(into: CompletableDeferred<Throwable?>) {
        checkNotNull(coroutineContext[Job]).invokeOnCompletion { cause -> into.complete(cause) }
    }

    /** 断开 / 关闭失败的日志恰一条 WARN：以操作标签开头、含异常类名、不含异常 message（只记类名 / 码）。 */
    private fun assertReleaseFailureLoggedOnce(label: String, errorClass: String = "IOException") {
        val logs = DebugLogger.snapshot().filter { it.message.startsWith(label) }
        assertEquals("release failure log entries: $logs", 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains(errorClass))
        assertFalse(logs.single().message.contains("secret"))
    }

    /**
     * 整轮经 Error 收敛成 UNKNOWN 的可观测契约（run.finishFatal）。终态按本轮计数映射、与回执同一结果：
     * 已有尝试过的动作（完成 / 失败 / 不确定 / 被扣住）即 PARTIAL_FAILED，一个都没尝试才是 FAILED。
     */
    private fun assertRunFailedUnknown(actual: RunObservation, counts: RunCounts) {
        assertEquals(false, actual.result)
        val (phase, status) = terminalByCounts(counts)
        assertEquals(phase, actual.progress.phase)
        assertFalse(actual.progress.isRunning)
        assertEquals(listOf(SyncOutcome(status, "UNKNOWN")), actual.lastSyncAttempts)
        assertEquals(listOf(counts), actual.counts)
    }

    /** 计数 → 期望终态（与引擎回执的映射一致，断言里独立写出来，不引用产品代码）。 */
    private fun terminalByCounts(counts: RunCounts): Pair<SyncPhase, SyncOutcome.Status> =
        if (counts.done + counts.failed + counts.uncertain + counts.held > 0) {
            SyncPhase.PARTIAL_FAILED to SyncOutcome.Status.PARTIAL_FAILED
        } else {
            SyncPhase.FAILED to SyncOutcome.Status.FAILED
        }

    // ------------------------------------------------- lane 退出：丢弃的实例绝不二次关闭

    @Test
    fun `discarded client is never closed twice by the lane exit`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        // 终态码（不重试）→ 失败动作丢弃：断开抛 Error；若 lane 退出又关一次，第二次断开抛 CE。
        val laneCompletion = CompletableDeferred<Throwable?>()
        coEvery { client.downloadTo("f.mp4", any(), any()) } coAnswers {
            recordLaneCompletion(laneCompletion)
            throw SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        }
        val discardFailure = LinkageError("discard")
        coEvery { client.disconnect() } throws discardFailure andThenThrows CancellationException("close")
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        // 丢弃断开的 Error 原样经 lane 边界逃出，由既有 finishFatal 按本轮计数收敛成终态（码 UNKNOWN），而不是被顶成取消。
        assertRunFailedUnknown(actual, RunCounts(failed = 1, notStarted = 1, code = SyncErrorCode.UNKNOWN))
        // 逃出 lane 的正是丢弃断开抛出的那个 Error：未被包装、未被替换，也没有挂上关闭的 CE。
        assertSame(discardFailure, laneCompletion.await())
        assertEquals(emptyList<Throwable>(), discardFailure.suppressed.toList())
        // 同一实例只释放一次：丢弃断开恰一次，lane 退出没有再关它。
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 0) { client.close() }
    }

    // ------------------------------------------------- lane 退出：与正在逃出的失败合流

    @Test
    fun `lane still owning the client keeps the work error over the close cancellation`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val workError = LinkageError("work")
        val closeCancellation = CancellationException("close")
        val laneCompletion = CompletableDeferred<Throwable?>()
        coEvery { client.downloadTo("f.mp4", any(), any()) } coAnswers {
            recordLaneCompletion(laneCompletion)
            throw workError
        }
        coEvery { client.close() } throws closeCancellation

        val actual = runOnSingleLane("f.mp4")

        // 工作的 Error 不经失败处理器（没有丢弃）；lane 退出时 close 的 CE 挂在它下面，Error 胜出。
        assertRunFailedUnknown(actual, RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN))
        // 可观察的胜出者就是工作的 Error 本身，关闭的 CE 恰好挂在它的 suppressed 里（而不是反过来）。
        assertSame(workError, laneCompletion.await())
        assertEquals(listOf<Throwable>(closeCancellation), workError.suppressed.toList())
        coVerify(exactly = 1) { client.close() }
        coVerify(exactly = 0) { client.disconnect() }
    }

    @Test
    fun `work cancellation stays the escaping exception when the lane close cancels too`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val workCancellation = CancellationException("work")
        val closeCancellation = CancellationException("close")
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws workCancellation
        coEvery { client.close() } throws closeCancellation
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        // 胜出的是工作的 CE，close 的 CE 挂在它下面；整轮照常进入取消。
        assertSame(workCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(listOf(closeCancellation), workCancellation.suppressed.toList())
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        assertEquals(listOf(RunCounts(notStarted = 2)), actual.counts)
        coVerify(exactly = 1) { client.close() }
    }

    @Test
    fun `ordinary close failure at the lane exit logs one safe warning and keeps the run completed`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        coEvery { client.close() } throws IOException("secret")
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        assertTrue(actual.result)
        assertNull(actual.escaped)
        assertEquals(SyncPhase.COMPLETED, actual.progress.phase)
        assertEquals(listOf(RunCounts(done = 1)), actual.counts)
        assertReleaseFailureLoggedOnce("lane close failed")
    }

    @Test
    fun `cancellation from the lane exit close without a primary cancels the whole run`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val closeCancellation = CancellationException("close")
        coEvery { client.close() } throws closeCancellation
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        assertSame(closeCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertFalse(actual.progress.isRunning)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        assertEquals(listOf(RunCounts(done = 1)), actual.counts)
        assertTrue(DebugLogger.snapshot().none { it.message.startsWith("lane close") })
    }

    // ------------------------------------------------- 多 lane：只有胜出的 CE 取消 worker

    /** 第二条 lane 的观测点：进入 downloadTo 后停到被取消，记下拿到的异常。 */
    private class OtherLane {
        val entered = CompletableDeferred<Unit>()
        val seen = AtomicReference<Throwable?>()

        suspend fun park(): Nothing {
            entered.complete(Unit)
            val seenOnCancel = runCatching { awaitCancellation() }.exceptionOrNull()
            seen.set(seenOnCancel)
            throw checkNotNull(seenOnCancel)
        }
    }

    /**
     * 多 lane 夹具：工厂依次给出两条 lane 的 client。第二条 lane 的 client 在 downloadTo 里停住（[OtherLane.park]）。
     * 返回第一条 lane 的 client；它的 downloadTo 要等第二条 lane 进入下载之后才发生。
     */
    private fun stubLanePair(otherLane: OtherLane): RemoteFileClient {
        val firstClient = mockk<RemoteFileClient>(relaxed = true)
        val secondClient = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returnsMany listOf(firstClient, secondClient)
        coEvery { secondClient.downloadTo(any(), any(), any()) } coAnswers { otherLane.park() }
        return firstClient
    }

    @Test
    fun `error winning at a lane boundary does not cancel the worker with the close cancellation`() = runTest {
        stubDownloadRun()
        val otherLane = OtherLane()
        val client = stubLanePair(otherLane)
        val workFailure = LinkageError("work")
        val closeCancellation = CancellationException("close")
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            otherLane.entered.await()
            throw workFailure
        }
        coEvery { client.close() } throws closeCancellation
        DebugLogger.clear()

        val actual = runOnLanePair("f.mp4", "g.mp4")

        // Error 胜出并经 lane 边界逃出 → 既有 finishFatal 收敛成 FAILED / UNKNOWN。
        assertRunFailedUnknown(actual, RunCounts(notStarted = 2, code = SyncErrorCode.UNKNOWN))
        // lane 边界抛出的是 Error[CE]：close 的 CE 挂在工作的 Error 下面。
        assertEquals(listOf(closeCancellation), workFailure.suppressed.toList())
        // 其余 lane 是随这个 Error 被结构化并发取消的，不是被 close 的 CE 经 lane 边界取消的。
        val seen = causeChain(checkNotNull(otherLane.seen.get()))
        assertTrue("cause chain: $seen", seen.contains(workFailure))
        assertFalse("cause chain: $seen", seen.contains(closeCancellation))
        coVerify(exactly = 1) { client.close() }
    }

    @Test
    fun `winning cancellation at a lane boundary cancels the other lanes with itself`() = runTest {
        stubDownloadRun()
        val otherLane = OtherLane()
        val client = stubLanePair(otherLane)
        val closeCancellation = CancellationException("close")
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            otherLane.entered.await()
            true
        }
        coEvery { client.close() } throws closeCancellation
        DebugLogger.clear()

        val actual = runOnLanePair("f.mp4", "g.mp4")

        assertSame(closeCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        assertEquals(listOf(RunCounts(done = 1, notStarted = 1)), actual.counts)
        // 只有胜出的 CE 经 lane 边界取消 worker：另一条 lane 拿到的取消以它为根因。
        val seen = causeChain(checkNotNull(otherLane.seen.get()))
        assertTrue("cause chain: $seen", seen.contains(closeCancellation))
        coVerify(exactly = 1) { client.close() }
    }

    // ------------------------------------------------- 多 lane：工作 CE 的取消窗口在 lane 关闭之前

    /**
     * 关闭窗口夹具：第二条 lane 的 client 在 `downloadTo` 里记下自己已进入下载，并等到第一条 lane 的出口
     * 关闭开始（[closeStarted]）之后才恢复传输；第一条 lane 的出口关闭在 NonCancellable 里挂起，直到第二条
     * lane 收尾或完成（[closesOfOther]）之后才正常返回。
     */
    private class CloseWindow {
        val entered = CompletableDeferred<Unit>()
        val closeStarted = CompletableDeferred<Unit>()
        val releaseClose = CompletableDeferred<Unit>()
        val closesOfOther = AtomicInteger()
    }

    /** 第一条 lane 开始关闭之后，让出若干拍给另一条 lane，再放行那次关闭。 */
    private fun TestScope.releaseCloseAfterOtherLaneSettles(window: CloseWindow): Job = launch {
        window.closeStarted.await()
        repeat(20) { if (window.closesOfOther.get() == 0) delay(1) }
        window.releaseClose.complete(Unit)
    }

    /** 按 [CloseWindow] 接线两条 lane 的 client：返回第一条与第二条 lane 的 client。 */
    private fun stubLanePairInCloseWindow(window: CloseWindow): Pair<RemoteFileClient, RemoteFileClient> {
        val firstClient = mockk<RemoteFileClient>(relaxed = true)
        val secondClient = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returnsMany listOf(firstClient, secondClient)
        coEvery { secondClient.downloadTo(any(), any(), any()) } coAnswers {
            window.entered.complete(Unit)
            window.closeStarted.await()
            true
        }
        coEvery { secondClient.close() } coAnswers { window.closesOfOther.incrementAndGet() }
        coEvery { firstClient.close() } coAnswers {
            window.closeStarted.complete(Unit)
            withContext(NonCancellable) { window.releaseClose.await() }
        }
        return firstClient to secondClient
    }

    @Test
    fun `work cancellation cancels the other lanes before the lane close starts`() = runTest {
        stubDownloadRun()
        val window = CloseWindow()
        val (client, otherClient) = stubLanePairInCloseWindow(window)
        val workCancellation = CancellationException("work")
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            window.entered.await()
            throw workCancellation
        }
        val watchdog = releaseCloseAfterOtherLaneSettles(window)
        try {
            val actual = runOnLanePair("f.mp4", "g.mp4")

            // 工作交上的 CE 在本 lane 的出口关闭开始之前就取消 worker：关闭等待期间另一条 lane 不再
            // 完成下载与提交。
            assertEquals(listOf(RunCounts(notStarted = 2)), actual.counts)
            assertSame(workCancellation, unwrap(checkNotNull(actual.escaped)))
            assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
            assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
            // 两条 lane 的关闭各一次。
            coVerify(exactly = 1) { client.close() }
            coVerify(exactly = 1) { otherClient.close() }
        } finally {
            watchdog.cancelAndJoin()
        }
    }

    @Test
    fun `cancellation from the failure handler cancels the other lanes before the lane close starts`() = runTest {
        stubDownloadRun()
        val window = CloseWindow()
        val (client, otherClient) = stubLanePairInCloseWindow(window)
        val businessFailure = SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        val handlerCancellation = CancellationException("diagnostic")
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            window.entered.await()
            throw businessFailure
        }
        // 失败处理块（诊断）抛 CE：它不经过 downloadOne 的 CE 补偿分支。
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws handlerCancellation
        val watchdog = releaseCloseAfterOtherLaneSettles(window)
        try {
            val actual = runOnLanePair("f.mp4", "g.mp4")

            // 失败处理块交上的 CE 同样在出口关闭开始之前取消 worker：另一条 lane 不再完成下载与提交。
            assertEquals(listOf(RunCounts(failed = 1, notStarted = 1)), actual.counts)
            assertSame(handlerCancellation, unwrap(checkNotNull(actual.escaped)))
            assertEquals(listOf<Throwable>(businessFailure), handlerCancellation.suppressed.toList())
            assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
            coVerify(exactly = 1) { client.close() }
            coVerify(exactly = 1) { otherClient.close() }
            // 处理块没有正常返回：没有丢弃断开。
            coVerify(exactly = 0) { client.disconnect() }
        } finally {
            watchdog.cancelAndJoin()
            unmockkObject(DebugLogger)
        }
    }

    // ------------------------------------------------- 重连前的断开：没有 primary

    @Test
    fun `ordinary failure of the disconnect before a connect retry logs one safe warning and retries`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT) andThen Unit
        coEvery { client.disconnect() } throws IOException("secret")
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        assertTrue("escaped=${actual.escaped}", actual.result)
        assertEquals(SyncPhase.COMPLETED, actual.progress.phase)
        coVerify(exactly = 2) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        // 重试复用同一个连接对象；lane 退出时关的是它仍然持有的这一个。
        coVerify(exactly = 1) { client.close() }
        assertReleaseFailureLoggedOnce("connect retry disconnect failed")
    }

    @Test
    fun `cancellation from the disconnect before a connect retry aborts the reconnect`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        val disconnectCancellation = CancellationException("disconnect")
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT)
        coEvery { client.disconnect() } throws disconnectCancellation
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        // 中止重连并原样穿过 lane 边界：整轮取消，没有退避后的第二次 connect。
        assertSame(disconnectCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        assertEquals(listOf(RunCounts(notStarted = 1)), actual.counts)
        coVerify(exactly = 1) { client.connect(any(), any()) }
        // 那次断开已经是这个实例的最后一次释放：lane 退出没有再关它。
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 0) { client.close() }
        assertTrue(DebugLogger.snapshot().none { it.message.startsWith("connect retry disconnect") })
    }

    @Test
    fun `error from the disconnect before a connect retry aborts the reconnect`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        val laneCompletion = CompletableDeferred<Throwable?>()
        coEvery { client.connect(any(), any()) } coAnswers {
            recordLaneCompletion(laneCompletion)
            throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT)
        }
        val disconnectError = LinkageError("disconnect")
        coEvery { client.disconnect() } throws disconnectError

        val actual = runOnSingleLane("f.mp4")

        assertRunFailedUnknown(actual, RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN))
        // 逃出 lane 的正是重连前断开抛出的那个 Error：建连失败已被处理、不是 primary，没有挂在它下面。
        assertSame(disconnectError, laneCompletion.await())
        assertEquals(emptyList<Throwable>(), disconnectError.suppressed.toList())
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 0) { client.close() }
    }

    // ------------------------------------------------- 初始建连：所有权先于 connect 登记

    @Test
    fun `half-built connect failing with cancellation is closed exactly once by the lane exit`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val connectCancellation = CancellationException("connect")
        coEvery { client.connect(any(), any()) } throws connectCancellation

        val actual = runOnSingleLane("f.mp4")

        assertSame(connectCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        // 半建连的实例由 lane 边界释放，恰一次。
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.close() }
        coVerify(exactly = 0) { client.disconnect() }
    }

    @Test
    fun `half-built connect failing with an error is closed exactly once by the lane exit`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val connectError = LinkageError("connect")
        val laneCompletion = CompletableDeferred<Throwable?>()
        coEvery { client.connect(any(), any()) } coAnswers {
            recordLaneCompletion(laneCompletion)
            throw connectError
        }

        val actual = runOnSingleLane("f.mp4")

        assertRunFailedUnknown(actual, RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN))
        // 逃出 lane 的正是 connect 抛出的那个 Error：lane 出口的关闭正常结束，没有在它下面挂任何异常。
        assertSame(connectError, laneCompletion.await())
        assertEquals(emptyList<Throwable>(), connectError.suppressed.toList())
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.close() }
        coVerify(exactly = 0) { client.disconnect() }
    }

    // ------------------------------------------------- 下载重试前的重连：同样没有 primary

    @Test
    fun `ordinary failure of the reconnect before a download retry logs one safe warning and reconnects`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        coEvery { client.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4") andThen true
        coEvery { client.disconnect() } throws IOException("secret")
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        assertTrue("escaped=${actual.escaped}", actual.result)
        assertEquals(SyncPhase.COMPLETED, actual.progress.phase)
        coVerify(exactly = 2) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 2) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 1) { client.close() }
        assertReleaseFailureLoggedOnce("download retry reconnect failed")
    }

    @Test
    fun `cancellation from the reconnect before a download retry aborts the retry`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val reconnectCancellation = CancellationException("reconnect")
        coEvery { client.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        coEvery { client.disconnect() } throws reconnectCancellation
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        // 中止重连并原样穿过 lane 边界：整轮取消，没有第二次下载尝试。
        assertSame(reconnectCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 1) { client.connect(any(), any()) }
        // 所有权已随断开解除：lane 退出没有再关它。
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 0) { client.close() }
        assertTrue(DebugLogger.snapshot().none { it.message.startsWith("download retry reconnect") })
    }

    @Test
    fun `error from the reconnect before a download retry aborts the retry`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        val laneCompletion = CompletableDeferred<Throwable?>()
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            recordLaneCompletion(laneCompletion)
            throw SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        }
        val reconnectError = LinkageError("reconnect")
        coEvery { client.disconnect() } throws reconnectError

        val actual = runOnSingleLane("f.mp4")

        assertRunFailedUnknown(actual, RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN))
        // 逃出 lane 的正是重连前断开抛出的那个 Error：业务失败已被处理、不是 primary，没有挂在它下面。
        assertSame(reconnectError, laneCompletion.await())
        assertEquals(emptyList<Throwable>(), reconnectError.suppressed.toList())
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 0) { client.close() }
    }

    @Test
    fun `a reconnect whose connect fails with cancellation is still closed once by the lane exit`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        val connectCancellation = CancellationException("reconnect")
        coEvery { client.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        coEvery { client.connect(any(), any()) } returns Unit andThenThrows connectCancellation
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4")

        // 断开正常结束后所有权已经恢复：重连的半建连由 lane 边界释放，恰一次。
        assertSame(connectCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 2) { client.connect(any(), any()) }
        // 一次重连前断开 + close() 委托的那一次断开。
        coVerify(exactly = 2) { client.disconnect() }
        coVerify(exactly = 1) { client.close() }
    }

    // ------------------------------------------------- 回归：连接对象复用与预约释放

    @Test
    fun `a discarded client is released once and the next action gets a fresh one`() = runTest {
        stubDownloadRun()
        val discardedClient = mockk<RemoteFileClient>(relaxed = true)
        val freshClient = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returnsMany listOf(discardedClient, freshClient)
        coEvery { discardedClient.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        coEvery { freshClient.downloadTo(any(), any(), any()) } returns true

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        assertFalse(actual.result)
        assertEquals(SyncPhase.PARTIAL_FAILED, actual.progress.phase)
        assertEquals(1, actual.progress.completedFiles)
        assertEquals(1, actual.progress.failedFiles)
        assertEquals(listOf(RunCounts(done = 1, failed = 1)), actual.counts)
        // 已丢弃的对象只释放一次；lane 退出只关它仍然持有的新实例。
        coVerify(exactly = 1) { discardedClient.disconnect() }
        coVerify(exactly = 0) { discardedClient.close() }
        coVerify(exactly = 1) { freshClient.close() }
        coVerify(exactly = 0) { freshClient.disconnect() }
        verify(exactly = 2) { clientFactory.create(SyncProtocol.SMB) }
    }

    @Test
    fun `ordinary failure of the failed download discard logs one safe warning and moves on`() = runTest {
        stubDownloadRun()
        val discardedClient = mockk<RemoteFileClient>(relaxed = true)
        val freshClient = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returnsMany listOf(discardedClient, freshClient)
        coEvery { discardedClient.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        coEvery { discardedClient.disconnect() } throws IOException("secret")
        coEvery { freshClient.downloadTo(any(), any(), any()) } returns true
        DebugLogger.clear()

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        // 丢弃断开抛普通异常：只记一条安全 WARN；已定结果不被改写，下一文件照常换用新客户端。
        assertFalse(actual.result)
        assertEquals(SyncPhase.PARTIAL_FAILED, actual.progress.phase)
        assertEquals(1, actual.progress.completedFiles)
        assertEquals(1, actual.progress.failedFiles)
        assertEquals(listOf(RunCounts(done = 1, failed = 1)), actual.counts)
        assertNull(actual.escaped)
        assertReleaseFailureLoggedOnce("failed download disconnect failed")
        coVerify(exactly = 1) { discardedClient.disconnect() }
        coVerify(exactly = 0) { discardedClient.close() }
        coVerify(exactly = 1) { freshClient.close() }
        coVerify(exactly = 0) { freshClient.disconnect() }
        verify(exactly = 2) { clientFactory.create(SyncProtocol.SMB) }
    }

    @Test
    fun `a discard that aborts the run still releases the volume reservation`() = runTest {
        stubDownloadRun()
        // 预约账本：同一时刻只容得下一个 1000 字节的文件在途。
        every { store.usableSpace() } returns 1000L
        val client = stubSingleClient()
        closeDelegatesToDisconnect(client)
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws
            SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        coEvery { client.disconnect() } throws LinkageError("discard") andThen Unit
        val publisher = SyncProgressPublisher()
        val pipeline = lanePipeline(publisher, singleLane = true)

        val aborted = runCapturing(pipeline, publisher, "f.mp4")
        val next = runCapturing(pipeline, publisher, "g.mp4")

        // 首个动作已尝试并失败、随后的丢弃断开逃出 Error：终态按本轮计数映射为 PARTIAL_FAILED（与回执一致）。
        assertEquals(SyncPhase.PARTIAL_FAILED, aborted.progress.phase)
        // 同一管线实例（同一预约账本）的下一轮仍能预约：失败动作的 finally 已放回它在途的字节。
        assertTrue("escaped=${next.escaped}", next.result)
        assertEquals(SyncPhase.COMPLETED, next.progress.phase)
        assertEquals(1, next.progress.completedFiles)
    }
}

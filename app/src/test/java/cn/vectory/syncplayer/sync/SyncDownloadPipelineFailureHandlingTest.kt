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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.OutputStream

/**
 * 下载 lane 的失败处理边界：逐文件失败处理分支（回滚补偿、计费与诊断）自身失败时，原业务失败不被替换。
 *
 * 夹具与 [SyncDownloadPipelineCleanupTest] 同形：单 lane 走外部卷（lanes = 1），管线与其存储端口共用
 * 测试调度器。失败诊断经日志后端替身注入（`DebugLogger.w` 抛出），管线入口的整轮失败处理拿到的异常
 * 经 `DebugLogger.e` 记下——逃出 lane、到达 `executeSyncLocked` 的就是它。
 *
 * 断言的是异常身份 / suppressed 顺序、结果码与计数、client 调用次数；不断言用户文案。
 */
class SyncDownloadPipelineFailureHandlingTest {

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
    private suspend fun runCapturing(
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

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    /**
     * 整轮经 Error 收敛成 UNKNOWN 的可观测契约（run.finishFatal）。终态按本轮计数映射、与回执同一结果：
     * 已有尝试过的动作（完成 / 失败 / 不确定 / 被扣住）即 PARTIAL_FAILED，一个都没尝试才是 FAILED。
     */
    private fun assertRunFailedUnknown(actual: RunObservation, counts: RunCounts) {
        assertEquals(false, actual.result)
        val (phase, status) = terminalByCounts(counts)
        assertEquals(phase, actual.progress.phase)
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

    /**
     * 日志后端替身：WARN 级写入一律抛出 [warnFailure]——逐文件失败诊断（`recordDownloadFailure` 的最后一行）
     * 自身失败。调用方负责 `unmockkObject(DebugLogger)`。
     */
    private fun stubFailingDiagnostic(warnFailure: Throwable) {
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws warnFailure
    }

    private fun assertDiagnosticFailedOnce() {
        verify(exactly = 1) { DebugLogger.w(any(), any(), any()) }
    }

    private fun pathNotFound(name: String) =
        SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = name)

    // ------------------------------------------------- 失败处理分支：诊断失败不替换原业务失败
    //
    // 观察点：管线入口把逃出 lane 的异常转成结果（FAILED + 码 / CANCELLED），不交回异常对象本身；身份经
    // 用例自己创建的异常实例观察——lane 出口的合流就发生在逃出的那个实例上（suppressed 原地追加）。

    @Test
    fun `a failing failure diagnostic keeps the business failure and its code`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val businessFailure = pathNotFound("f.mp4")
        val diagnosticFailure = IllegalStateException("diagnostic")
        val closeCancellation = CancellationException("close")
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws businessFailure
        coEvery { client.close() } throws closeCancellation
        stubFailingDiagnostic(diagnosticFailure)
        try {
            val actual = runOnSingleLane("f.mp4")

            // 管线入口收到的仍是原业务码：终态按本轮计数映射——该动作已尝试并失败，整轮 PARTIAL_FAILED，
            // 回执不是 UNKNOWN。
            assertEquals(listOf(RunCounts(failed = 1, code = SyncErrorCode.PATH_NOT_FOUND)), actual.counts)
            assertEquals(false, actual.result)
            assertEquals(SyncPhase.PARTIAL_FAILED, actual.progress.phase)
            assertEquals(
                listOf(SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, SyncErrorCode.PATH_NOT_FOUND.name)),
                actual.lastSyncAttempts,
            )
            // 逃出的是原业务异常本身：诊断异常挂在它下面，出口关闭的 CE 随后追加——顺序 [d, ce]。
            assertEquals(
                listOf<Throwable>(diagnosticFailure, closeCancellation),
                businessFailure.suppressed.toList(),
            )
            // 处理块没有正常返回：没有丢弃断开，lane 退出关的是它仍然持有的实例，恰一次。
            coVerify(exactly = 0) { client.disconnect() }
            coVerify(exactly = 1) { client.close() }
            assertDiagnosticFailedOnce()
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    @Test
    fun `a cancellation raised by the failure diagnostic takes over with the business failure attached`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val businessFailure = pathNotFound("f.mp4")
        val diagnosticCancellation = CancellationException("diagnostic")
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws businessFailure
        stubFailingDiagnostic(diagnosticCancellation)
        try {
            val actual = runOnSingleLane("f.mp4")

            // 取消接任：原业务失败挂在它下面；整轮进入取消，不落进整轮失败 / 致命处理。
            assertSame(diagnosticCancellation, unwrap(checkNotNull(actual.escaped)))
            assertEquals(listOf<Throwable>(businessFailure), diagnosticCancellation.suppressed.toList())
            assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
            assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
            assertEquals(listOf(RunCounts(failed = 1)), actual.counts)
            verify(exactly = 0) { DebugLogger.e(any(), any(), any()) }
            // 处理块没有正常返回：没有丢弃断开，lane 退出关的是它仍然持有的实例，恰一次。
            coVerify(exactly = 0) { client.disconnect() }
            coVerify(exactly = 1) { client.close() }
            assertDiagnosticFailedOnce()
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    @Test
    fun `an error raised by the failure diagnostic wins with the business failure attached`() = runTest {
        stubDownloadRun()
        val client = stubSingleClient()
        val businessFailure = pathNotFound("f.mp4")
        val diagnosticError = LinkageError("diagnostic")
        val closeCancellation = CancellationException("close")
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws businessFailure
        coEvery { client.close() } throws closeCancellation
        stubFailingDiagnostic(diagnosticError)
        try {
            val actual = runOnSingleLane("f.mp4")

            // 最早的 Error 胜出：原业务失败先挂上，出口关闭的 CE 随后追加；整轮经 finishFatal 收敛。
            assertEquals(
                listOf<Throwable>(businessFailure, closeCancellation),
                diagnosticError.suppressed.toList(),
            )
            assertRunFailedUnknown(actual, RunCounts(failed = 1, code = SyncErrorCode.UNKNOWN))
            // 处理块没有正常返回：没有丢弃断开，lane 退出关的是它仍然持有的实例，恰一次。
            coVerify(exactly = 0) { client.disconnect() }
            coVerify(exactly = 1) { client.close() }
            assertDiagnosticFailedOnce()
        } finally {
            unmockkObject(DebugLogger)
        }
    }
}

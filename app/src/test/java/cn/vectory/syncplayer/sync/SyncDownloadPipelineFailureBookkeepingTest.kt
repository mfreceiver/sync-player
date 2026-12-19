package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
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
import cn.vectory.syncplayer.data.repository.SyncSourceCredentialUncertainException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stage 11c / ADR-025：失败处理分支里的簿记写入同样是 best-effort。
 *
 * 运行结果一旦确定，之后的每一笔写入都是簿记：`lastSync` 快照、同步历史里的失败行、旧日志清理。
 * 簿记写入抛普通 Exception 时只尝试记日志（SyncSafeLog：仅类名/码）；日志后端正常返回时不改变运行结果：
 *  - 不改判已确定的运行（全成功轮仍 COMPLETED、返回 true）；
 *  - 不用 UNKNOWN 遮蔽真实错误码；
 *  - 不跳过其后仍可执行的簿记；
 *  - 簿记调用抛出的 CancellationException 原样传播（CE-first）。
 *
 * 本组用例可在 `runVolume` 调用 `storagePort.isExternalVolume(volumeId)` 时触发 run 级普通异常分支
 * （catch-all），此时尚未执行本卷的文件动作。
 * 文件动作的普通失败由单文件处理器记账，处理器正常返回即完成转换，若其抛出异常则先由
 * `handling(e)` 合流，普通异常保留原业务异常及其码，CE 或 Error 接任并携带原业务异常。
 * 管线按 lane 收尾后到达入口的胜者分派，普通异常进入 catch-all，CE 进入取消分支，Error 进入致命分支。
 * 测试源集的 LegacySyncStoragePort 在该处不会抛出，故这一组用 mock 端口。
 *
 * 用例分组：前三组为红用例（修复前失败）；随后一组是基线（修复前后都必须通过）——
 * catch-all 的 FAILED 终态保留已发布的计数；最后一组为 CE-first 回归锁（同上）。
 *
 * Stage 11d / ADR-027 追加一组：单文件失败处理器的 `DOWNLOAD` / `FAILED` 审计行同样是 best-effort——
 * 审计行写抛普通异常且日志后端正常返回时不改变结果；修复前它外抛，经 handling 与原失败合流后
 * 终止 lane，带着原失败的业务码把一次单文件失败升级成整轮 FAILED（红用例）。
 * CE-first 回归锁：审计行 / 失败后断连里抛出的 CancellationException 在 lane 边界取消整轮
 * （Sol 第 7 轮修复 C：此前它只停掉一条 lane，整轮照常收尾成 PARTIAL_FAILED）。
 */
class SyncDownloadPipelineFailureBookkeepingTest {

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
    private val publisher = SyncProgressPublisher()
    private val deleteExecutor = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository)
    )
    private val videoMetadataExtractor = mockk<VideoMetadataExtractor>(relaxed = true)
    private val imageMetadataExtractor = mockk<ImageMetadataExtractor>(relaxed = true)
    private val sut = SyncDownloadPipeline(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
        clientFactory, storagePaths, context, publisher, deleteExecutor,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository)
    )
    private val port = mockk<SyncStoragePort>()

    private fun dlAction(name: String = "f.mp4") =
        SyncAction(SyncActionType.DOWNLOAD, name, 1000L, 0L)

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncSourceRepository.getById(10L) } returns SyncSource(
            id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
            username = "u", password = "p"
        )
    }

    private fun stubPreflight() {
        stubBasics()
        every { storagePaths.toLocalRelativePath(any(), any()) } returns "videos/f.mp4"
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns null
    }

    /** 单文件成功下载 harness（同 SyncDownloadPipelineTest.stubDownloadRun）；返回 lane client 供覆写 downloadTo。 */
    private fun stubDownloadRun(): RemoteFileClient {
        stubBasics()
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
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.downloadTo(any(), any(), any()) } returns true
        return client
    }

    /**
     * run 级 catch-all 的入口：卷判定抛出 [failure]（预检通过、尚未派发任何文件）。
     * 返回挂了 mock 端口的管线。
     */
    private fun stubLaneDecisionFailure(failure: Throwable): SyncDownloadPipeline {
        stubPreflight()
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget("card")
        coEvery { port.usableSpace(SyncVolumeTarget("card")) } returns SyncSpaceOutcome.Available(Long.MAX_VALUE)
        every { port.isExternalVolume("card") } throws failure
        return SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            storagePort = port
        )
    }

    /** 记录每次 lastSync 快照写入尝试的 [SyncOutcome]；第 [failingCall] 次调用（1 起）抛 [exception]。 */
    private fun snapshotWriteThrows(exception: Throwable, failingCall: Int = 1): MutableList<SyncOutcome> {
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            attempts.add(secondArg())
            if (attempts.size == failingCall) throw exception
        }
        return attempts
    }

    /** 跑一次单文件下载，返回逃出 `executeSyncLocked` 的异常（null = 正常返回）。 */
    private suspend fun executeCapturingEscape(pipeline: SyncDownloadPipeline = sut): Throwable? = try {
        pipeline.executeSyncLocked(1L, listOf(dlAction()), emptyList())
        null
    } catch (e: Throwable) {
        e
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private fun verifyFailedHistoryLine(exactly: Int) {
        coVerify(exactly = exactly) { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) }
    }

    private fun bookkeepingFailureLogs(prefix: String): List<DebugLogger.LogEntry> =
        DebugLogger.snapshot().filter { it.message.startsWith(prefix) }

    /** 簿记失败日志恰一条 WARN：以操作标签开头、含异常类名、不含异常 message（敏感红线：只记类名/码）。 */
    private fun assertBookkeepingFailureLoggedOnce(prefix: String, errorClass: String = "IOException") {
        val logs = bookkeepingFailureLogs(prefix)
        assertEquals("bookkeeping failure log entries: $logs", 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains(errorClass))
        assertFalse(logs.single().message.contains("db"))
    }

    /**
     * 委托 [base]：id 为 [externalRowId] 的既有行解析到外部卷 `card`，其余行为同 [base]；
     * `card` 的 lane 判定（`runVolume` 首条语句）抛 [failure]。用于「前一个卷的文件已完成、
     * 后一个卷才失败」的基线。
     */
    private class LaterVolumeFailurePort(
        private val base: SyncStoragePort,
        private val externalRowId: Long,
        private val failure: Throwable,
    ) : SyncStoragePort by base {
        override suspend fun resolveRef(id: Long): SyncStorageRef? =
            if (id == externalRowId) SyncStorageRef(id = id, volumeId = "card") else base.resolveRef(id)

        override fun isExternalVolume(volumeId: String): Boolean =
            if (volumeId == "card") throw failure else base.isExternalVolume(volumeId)
    }

    // ------------------------------------------------- run 级 catch-all：lastSync 快照（红用例）

    @Test
    fun `catch-all keeps the carried code and counts when the snapshot write throws`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        val attempts = snapshotWriteThrows(IOException("db"))
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = pipeline.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR)), counts)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_ERROR")), attempts)
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed")
    }

    @Test
    fun `catch-all keeps the carried code when the snapshot write throws a sync exception`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        snapshotWriteThrows(SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD))
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = pipeline.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR)), counts)
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed", errorClass = "SyncException")
    }

    @Test
    fun `credential-uncertain route keeps its code and counts when the snapshot write throws`() = runTest {
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncSourceRepository.getById(10L) } throws SyncSourceCredentialUncertainException(sourceId = 10L)
        val attempts = snapshotWriteThrows(IOException("db"))
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.AUTHENTICATION_FAILED)), counts)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "AUTHENTICATION_FAILED")), attempts)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed")
    }

    // ------------------------------------------------- run 级 catch-all：同步历史失败行（红用例）

    @Test
    fun `catch-all keeps the carried code and counts when the history line throws`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws IOException("db")
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = pipeline.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR)), counts)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_ERROR"))
        }
        assertBookkeepingFailureLoggedOnce("sync history bookkeeping failed")
    }

    @Test
    fun `catch-all keeps the carried code when the history line throws a sync exception`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = pipeline.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR)), counts)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_ERROR"))
        }
        assertBookkeepingFailureLoggedOnce("sync history bookkeeping failed", errorClass = "SyncException")
    }

    // ------------------------------------------------- 全成功轮：旧日志清理（红用例）

    @Test
    fun `successful run stays COMPLETED and returns true when old-log pruning throws`() = runTest {
        stubDownloadRun()
        coEvery { syncLogRepository.clearOldLogs() } throws IOException("db")
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertTrue(result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(1, publisher.value.completedFiles)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(listOf(RunCounts(done = 1)), counts)
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.SUCCESS)) }
        verifyFailedHistoryLine(exactly = 0)
        assertBookkeepingFailureLoggedOnce("old-log pruning failed")
    }

    @Test
    fun `successful run stays COMPLETED when old-log pruning throws a sync exception`() = runTest {
        stubDownloadRun()
        coEvery { syncLogRepository.clearOldLogs() } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertTrue(result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertEquals(listOf(RunCounts(done = 1)), counts)
        verifyFailedHistoryLine(exactly = 0)
        assertBookkeepingFailureLoggedOnce("old-log pruning failed", errorClass = "SyncException")
    }

    // ------------------------------------------------- 致命轮：同步历史失败行（红用例）

    @Test
    fun `fatal run still returns false with UNKNOWN when the history line throws`() = runTest {
        val client = stubDownloadRun()
        coEvery { client.downloadTo(any(), any(), any()) } throws OutOfMemoryError("oom-like")
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws IOException("db")
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "UNKNOWN")), attempts)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN)), counts)
        assertBookkeepingFailureLoggedOnce("sync history bookkeeping failed")
    }

    @Test
    fun `fatal run keeps UNKNOWN when the history line throws a sync exception`() = runTest {
        val client = stubDownloadRun()
        coEvery { client.downloadTo(any(), any(), any()) } throws OutOfMemoryError("oom-like")
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "UNKNOWN")), attempts)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN)), counts)
        assertBookkeepingFailureLoggedOnce("sync history bookkeeping failed", errorClass = "SyncException")
    }

    // ------------------------------------------------- 基线：catch-all 的 FAILED 终态保留已发布的计数（修复前后都必须通过）

    @Test
    fun `catch-all keeps the counters published so far when a later volume fails its lane decision`() = runTest {
        // 首个文件下载完成；第二个文件所在的外部卷在 lane 判定处抛 SyncException → catch-all
        // 的终态必须保留已完成的计数（BUG-008 同源：终态 copy 当前进度，不得回到
        // "0 of 0"），并把尚未开始的那个文件如实上报；终态按这组计数映射为 PARTIAL_FAILED（与回执一致）。
        stubDownloadRun()
        coEvery { videoRepository.getByRelativePathAndRelationId("videos/g.mp4", 1L) } returns VideoItemEntity(
            id = 200L, syncRelationId = 1L, relativePath = "videos/g.mp4", fileName = "g.mp4", fileSize = 1000L
        )
        val pipeline = SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            storagePort = LaterVolumeFailurePort(
                LegacySyncStoragePort(storeLazy, videoRepository), externalRowId = 200L,
                failure = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD),
            )
        )
        val counts = mutableListOf<RunCounts>()

        val result = pipeline.executeSyncLocked(
            1L, listOf(dlAction(), SyncAction(SyncActionType.DOWNLOAD, "g.mp4", 1000L, 0L)), emptyList(),
            publishCounts = { counts.add(it) }
        )

        assertFalse(result)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(2, publisher.value.totalFiles)
        assertEquals(1, publisher.value.completedFiles)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(listOf(RunCounts(done = 1, notStarted = 1, code = SyncErrorCode.STORAGE_ERROR)), counts)
    }

    // ------------------------------------------------- CE-first（回归锁：修复前后都必须通过）

    @Test
    fun `cancellation exception from the catch-all snapshot write propagates`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        val cancellation = CancellationException("cancel-bookkeeping")
        snapshotWriteThrows(cancellation)
        DebugLogger.clear()

        val thrown = executeCapturingEscape(pipeline)

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        verifyFailedHistoryLine(exactly = 0)
        assertTrue(bookkeepingFailureLogs("lastSync bookkeeping failed").isEmpty())
    }

    @Test
    fun `cancellation exception from the catch-all history line propagates`() = runTest {
        val pipeline = stubLaneDecisionFailure(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD))
        val cancellation = CancellationException("cancel-bookkeeping")
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape(pipeline)

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_ERROR")), attempts)
        assertTrue(bookkeepingFailureLogs("sync history bookkeeping failed").isEmpty())
    }

    @Test
    fun `cancellation exception from old-log pruning after a successful run propagates`() = runTest {
        stubDownloadRun()
        val cancellation = CancellationException("cancel-bookkeeping")
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            attempts.add(secondArg())
        }
        coEvery { syncLogRepository.clearOldLogs() } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertEquals(
            listOf(SyncOutcome(SyncOutcome.Status.SUCCESS), SyncOutcome(SyncOutcome.Status.CANCELLED)),
            attempts
        )
        coVerify(exactly = 1) { syncLogRepository.clearOldLogs() }
        assertTrue(bookkeepingFailureLogs("old-log pruning failed").isEmpty())
    }

    @Test
    fun `cancellation exception from the history line of a fatal run propagates`() = runTest {
        val client = stubDownloadRun()
        val cancellation = CancellationException("cancel-bookkeeping")
        coEvery { client.downloadTo(any(), any(), any()) } throws OutOfMemoryError("oom-like")
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }
        coEvery { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "UNKNOWN")), attempts)
        assertTrue(bookkeepingFailureLogs("sync history bookkeeping failed").isEmpty())
    }

    // ------------------------------------------------- 单文件失败处理器：DOWNLOAD / FAILED 审计行
    //
    // Stage 11d / ADR-027：单文件失败由失败处理器就地计费（失败计数、离线卷、复审码、
    // DOWNLOAD / FAILED 审计行），整轮结果要到 finishRun 才定下。审计行一旦外抛普通异常，
    // 它挂在原失败之下，原失败离开 Lane → 取消同卷其余 lane → 落入 run 级 catch-all：整轮被判
    // FAILED，码取自原失败（未分类时是 UNKNOWN），排在同一条 lane 里的后续文件不再处理。
    // 失败处理器内部抛出的 CE 则在 lane 边界取消整轮（见本文件末尾两条 `cancels the whole run` 用例）。

    /** 两文件下载一次运行的观测：与「审计行不抛」的对照运行逐字段相等，才算结果不受簿记影响。 */
    private class TwoDownloadObservation(val result: Boolean, val escaped: Throwable?, val progress: SyncProgress) {
        lateinit var counts: List<RunCounts>
        lateinit var lastSyncAttempts: List<SyncOutcome>
        var secondFileTransfers = 0
        var finalizations = 0
    }

    /**
     * 把内部卷报告为外部卷：lane 数降为 1，两个文件必然在同一条 lane 上先后处理——
     * 「失败处理器之后 lane 是否还活着」因此可以被第二个文件的成败直接观测。
     */
    private class SingleLanePort(base: SyncStoragePort) : SyncStoragePort by base {
        override fun isExternalVolume(volumeId: String): Boolean = true
    }

    /**
     * 两文件下载：`f.mp4` 的传输以 [firstFailure] 失败（终态码，不重试），`g.mp4` 正常下载；
     * [historyLineFailure] 非 null 时 `DOWNLOAD` / `FAILED` 审计行抛出它；[disconnectFailure]
     * 非 null 时失败处理器收尾处的 `disconnect()` 抛出它。每次调用使用全新的
     * publisher / 管线；lane 调度器取测试调度器，两个文件在单条 lane 上按派发顺序处理。
     */
    private suspend fun TestScope.runTwoDownloads(
        firstFailure: Exception,
        historyLineFailure: Throwable? = null,
        disconnectFailure: Throwable? = null,
    ): TwoDownloadObservation {
        val laneDispatcher = StandardTestDispatcher(testScheduler)
        val runPublisher = SyncProgressPublisher()
        val port = SingleLanePort(
            LegacySyncStoragePort(storeLazy, videoRepository, ioDispatcher = laneDispatcher)
        )
        val pipeline = SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, runPublisher,
            SyncDeleteExecutor(
                syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
                syncLogRepository, clientFactory, storagePaths, context, runPublisher, storagePort = port
            ),
            ioDispatcher = laneDispatcher, storagePort = port
        )
        val client = stubDownloadRun()
        coEvery { store.openWriteSink(any(), any()) } coAnswers { mockk<OutputStream>(relaxed = true) }
        coEvery { client.downloadTo("f.mp4", any(), any()) } throws firstFailure
        val secondFileTransfers = AtomicInteger()
        coEvery { client.downloadTo("g.mp4", any(), any()) } coAnswers {
            secondFileTransfers.incrementAndGet()
            true
        }
        val finalizations = AtomicInteger()
        coEvery { store.finalize(any()) } coAnswers {
            finalizations.incrementAndGet()
            true
        }
        historyLineFailure?.let { failure ->
            coEvery { syncLogRepository.log("DOWNLOAD", "", "FAILED", false, any(), any()) } throws failure
        }
        disconnectFailure?.let { failure -> coEvery { client.disconnect() } throws failure }
        val lastSyncAttempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            lastSyncAttempts.add(secondArg())
        }
        val counts = mutableListOf<RunCounts>()

        val (result, escaped) = try {
            pipeline.executeSyncLocked(
                1L, listOf(dlAction(), dlAction("g.mp4")), emptyList(), publishCounts = { counts.add(it) }
            ) to null
        } catch (e: Throwable) {
            false to e
        }
        val progress = runPublisher.value

        return TwoDownloadObservation(result, escaped, progress).also {
            it.counts = counts.toList()
            it.lastSyncAttempts = lastSyncAttempts.toList()
            it.secondFileTransfers = secondFileTransfers.get()
            it.finalizations = finalizations.get()
        }
    }

    private fun assertSameRun(control: TwoDownloadObservation, actual: TwoDownloadObservation) {
        assertNull("bookkeeping failure must not escape the pipeline", actual.escaped)
        assertEquals(control.result, actual.result)
        assertEquals(control.counts, actual.counts)
        assertEquals(control.progress.phase, actual.progress.phase)
        assertEquals(control.progress.isRunning, actual.progress.isRunning)
        assertEquals(control.progress.completedFiles, actual.progress.completedFiles)
        assertEquals(control.progress.failedFiles, actual.progress.failedFiles)
        assertEquals(control.progress.totalFiles, actual.progress.totalFiles)
        assertEquals(control.lastSyncAttempts, actual.lastSyncAttempts)
        assertEquals(control.secondFileTransfers, actual.secondFileTransfers)
        assertEquals(control.finalizations, actual.finalizations)
    }

    @Test
    fun `single-file failure stays local when its audit line throws`() = runTest {
        val failure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        val control = runTwoDownloads(failure)

        assertEquals(false, control.result)
        assertEquals(listOf(RunCounts(done = 1, failed = 1)), control.counts)
        assertEquals(SyncPhase.PARTIAL_FAILED, control.progress.phase)
        assertEquals(1, control.secondFileTransfers)
        assertEquals(1, control.finalizations)
        DebugLogger.clear()

        val actual = runTwoDownloads(failure, historyLineFailure = IOException("db"))

        assertSameRun(control, actual)
        assertEquals(1, actual.finalizations)
        assertBookkeepingFailureLoggedOnce("download history bookkeeping failed")
    }

    @Test
    fun `single-file failure stays local when its audit line throws a sync exception`() = runTest {
        val failure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        val control = runTwoDownloads(failure)
        DebugLogger.clear()

        val actual = runTwoDownloads(
            failure, historyLineFailure = SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        )

        assertSameRun(control, actual)
        assertEquals(1, actual.finalizations)
        assertBookkeepingFailureLoggedOnce("download history bookkeeping failed", errorClass = "SyncException")
    }

    @Test
    fun `review code of a single-file failure survives an audit line that throws`() = runTest {
        val control = runTwoDownloads(RemoteDownloadReviewRequired())

        assertEquals(false, control.result)
        assertEquals(listOf(RunCounts(done = 1, failed = 1, code = SyncErrorCode.SCAN_INCOMPLETE)), control.counts)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, failedCount = 1)), control.lastSyncAttempts)
        assertEquals(1, control.finalizations)
        DebugLogger.clear()

        val actual = runTwoDownloads(RemoteDownloadReviewRequired(), historyLineFailure = IOException("db"))

        assertSameRun(control, actual)
        assertBookkeepingFailureLoggedOnce("download history bookkeeping failed")
    }

    // CE-first：失败处理器内部抛出的 CancellationException（审计行、失败后的断连）不被吞、
    // 不被记成簿记失败，并且与主路径上的 CE 同样让**整轮**进入取消路径——CE 传播到调用方、
    // 进度相位 CANCELLED、lastSync 记 CANCELLED。结构化并发把子协程的 CancellationException
    // 视作「该子协程取消」而不取消父 scope，所以取消必须发生在 lane 边界；在那之前，
    // 同一种 CE 只停掉一条 lane，整轮照常收尾成 PARTIAL_FAILED。
    // 「同 lane 后续文件 notStarted」只是取消的副作用，不再是契约本身。

    @Test
    fun `cancellation exception from the audit line of a single-file failure cancels the whole run`() = runTest {
        val cancellation = CancellationException("cancel-bookkeeping")
        DebugLogger.clear()

        val actual = runTwoDownloads(
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4"),
            historyLineFailure = cancellation,
        )

        assertSame(cancellation, unwrap(checkNotNull(actual.escaped)))
        assertWholeRunCancelled(actual)
        assertTrue(bookkeepingFailureLogs("download history bookkeeping failed").isEmpty())
    }

    @Test
    fun `cancellation exception from the disconnect after a single-file failure cancels the whole run`() = runTest {
        val cancellation = CancellationException("cancel-disconnect")
        DebugLogger.clear()

        val actual = runTwoDownloads(
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4"),
            disconnectFailure = cancellation,
        )

        assertSame(cancellation, unwrap(checkNotNull(actual.escaped)))
        assertWholeRunCancelled(actual)
        assertTrue(bookkeepingFailureLogs("download history bookkeeping failed").isEmpty())
    }

    /** 整轮取消的可观测契约：相位 CANCELLED、不再运行、lastSync 记 CANCELLED、后续文件未开始。 */
    private fun assertWholeRunCancelled(actual: TwoDownloadObservation) {
        assertEquals(false, actual.result)
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertEquals(false, actual.progress.isRunning)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), actual.lastSyncAttempts)
        assertEquals(listOf(RunCounts(failed = 1, notStarted = 1)), actual.counts)
        assertEquals(0, actual.secondFileTransfers)
        assertEquals(0, actual.finalizations)
    }
}

package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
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
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream

/**
 * Stage 11b / ADR-024：终态簿记（relation `lastSync` 快照）是 best-effort。
 *
 * 快照写入属于结果簿记：写抛普通异常时尝试记日志（SyncSafeLog：仅类名/码），
 * 日志后端正常返回时不改变本轮运行结果：
 *  - 预检失败分支：仍发布 FAILED 进度、返回 false，计数码保持预检码（不被 UNKNOWN 遮蔽）；
 *  - 全成功轮：仍 COMPLETED、返回 true、仍清理旧日志；
 *  - 致命（非 Exception 的 Throwable）轮：仍写 SYNC 失败日志、返回 false；
 *  - CE-first：写入抛出的 CancellationException 原样传播（不吞、不记为失败、不替换）。
 *
 * 用例分组：前四条为红用例（修复前失败），其后为回归锁（修复前后都必须通过）。
 * 取消收尾点 `finishCancellation` 的既有逻辑未改，这里只锁「原始取消优先」不被波及。
 */
class SyncDownloadPipelineTerminalBookkeepingTest {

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

    private fun dlAction() = SyncAction(SyncActionType.DOWNLOAD, "f.mp4", 1000L, 0L)

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncSourceRepository.getById(10L) } returns SyncSource(
            id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
            username = "u", password = "p"
        )
    }

    /** 预检路径的最小 stub：无 existing 行，`store.usableSpace()` 保持 relaxed 默认 0。 */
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

    /** 预检「卷不可用」需要 `SyncSpaceOutcome.Unavailable`——测试源集的 LegacySyncStoragePort 恒 Available，改用 mock 端口。 */
    private fun pipelineWith(port: SyncStoragePort) = SyncDownloadPipeline(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
        clientFactory, storagePaths, context, publisher, deleteExecutor,
        storagePort = port
    )

    /**
     * 终态簿记写入故障替身：记录每次尝试写入的 [SyncOutcome]，第 [failingCall] 次调用（1 起）抛 [exception]，
     * 其余调用成功——把「单次写入失败」与之后的写入隔离开。返回写入尝试的观测列表。
     */
    private fun terminalWriteThrows(exception: Throwable, failingCall: Int = 1): MutableList<SyncOutcome> {
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            attempts.add(secondArg())
            if (attempts.size == failingCall) throw exception
        }
        return attempts
    }

    /** 跑一次单文件下载，返回逃出 `executeSyncLocked` 的异常（null = 正常返回）。 */
    private suspend fun executeCapturingEscape(): Throwable? = try {
        sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())
        null
    } catch (e: Throwable) {
        e
    }

    private fun bookkeepingFailureLogs(): List<DebugLogger.LogEntry> =
        DebugLogger.snapshot().filter { it.message.startsWith(BOOKKEEPING_LOG_PREFIX) }

    /** 簿记失败日志恰一条 WARN：以操作标签开头、含异常类名、不含异常 message（敏感红线：只记类名/码）。 */
    private fun assertBookkeepingFailureLoggedOnce() {
        val logs = bookkeepingFailureLogs()
        assertEquals("bookkeeping failure log entries: $logs", 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains("IOException"))
        assertFalse(logs.single().message.contains("db"))
    }

    // ------------------------------------------------------------------ 预检失败分支（红用例）

    @Test
    fun `insufficient-space preflight keeps FAILED and its code when the snapshot write throws`() = runTest {
        stubPreflight()
        val attempts = terminalWriteThrows(IOException("db"))
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) })

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.INSUFFICIENT_SPACE)), counts)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "INSUFFICIENT_SPACE")), attempts)
        assertBookkeepingFailureLoggedOnce()
    }

    @Test
    fun `unavailable-volume preflight keeps FAILED and its code when the snapshot write throws`() = runTest {
        stubPreflight()
        val port = mockk<SyncStoragePort>()
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget("card")
        coEvery { port.usableSpace(SyncVolumeTarget("card")) } returns
            SyncSpaceOutcome.Unavailable(SyncErrorCode.STORAGE_UNAVAILABLE)
        val attempts = terminalWriteThrows(IOException("db"))
        val counts = mutableListOf<RunCounts>()
        DebugLogger.clear()

        val result = pipelineWith(port).executeSyncLocked(
            1L, listOf(dlAction()), emptyList(), publishCounts = { counts.add(it) }
        )

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_UNAVAILABLE)), counts)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_UNAVAILABLE")), attempts)
        assertBookkeepingFailureLoggedOnce()
    }

    // ------------------------------------------------------------------ 终态路径（红用例）

    @Test
    fun `fully successful run stays COMPLETED and returns true when the snapshot write throws`() = runTest {
        stubDownloadRun()
        val attempts = terminalWriteThrows(IOException("db"))
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue("a fully successful run must return true (phase=${publisher.value.phase})", result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.SUCCESS)), attempts)
        coVerify(exactly = 1) { syncLogRepository.clearOldLogs() }
        coVerify(exactly = 0) { syncLogRepository.log("SYNC", any(), "FAILED", any(), any(), any()) }
        assertBookkeepingFailureLoggedOnce()
    }

    @Test
    fun `fatal run still writes its sync log and returns false when the snapshot write throws`() = runTest {
        val client = stubDownloadRun()
        coEvery { client.downloadTo(any(), any(), any()) } throws OutOfMemoryError("oom-like")
        val attempts = terminalWriteThrows(IOException("db"))
        DebugLogger.clear()

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "UNKNOWN")), attempts)
        coVerify(exactly = 1) { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) }
        assertBookkeepingFailureLoggedOnce()
    }

    // ------------------------------------------------------------------ 致命轮终态与回执同一映射（P2）

    @Test
    fun `fatal run after an ordinary download failure settles to PARTIAL_FAILED like its receipt`() = runTest {
        // 内部卷 lane=MAX_CONCURRENCY：两条下载各占一条 lane。g 先普通失败并记完失败账，f 才抛
        // Error——保证 finishFatal 面对的是「已尝试且已有失败」的运行计数，而不是阶段前的空计数。
        val failureRecorded = CompletableDeferred<Unit>()
        val client = stubDownloadRun()
        coEvery { client.downloadTo(eq("g.mp4"), any(), any()) } returns false
        coEvery { syncLogRepository.log("DOWNLOAD", any(), "FAILED", any(), any(), any()) } coAnswers {
            failureRecorded.complete(Unit)
        }
        coEvery { client.downloadTo(eq("f.mp4"), any(), any()) } coAnswers {
            failureRecorded.await()
            throw OutOfMemoryError("oom-like")
        }
        val snapshots = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { snapshots.add(secondArg()) }
        val counts = mutableListOf<RunCounts>()

        val result = sut.executeSyncLocked(
            1L,
            listOf(
                SyncAction(SyncActionType.DOWNLOAD, "f.mp4", 1000L, 0L),
                SyncAction(SyncActionType.DOWNLOAD, "g.mp4", 1000L, 0L),
            ),
            emptyList(),
            publishCounts = { counts.add(it) },
        )

        assertFalse(result)
        assertFalse(publisher.value.isRunning)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(listOf(RunCounts(done = 0, failed = 1, notStarted = 1, code = SyncErrorCode.UNKNOWN)), counts)
        assertEquals(
            listOf(SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, errorCode = SyncErrorCode.UNKNOWN.name)),
            snapshots
        )
        coVerify(exactly = 1) { syncLogRepository.log("SYNC", "", "FAILED", false, null, any()) }
    }

    // ------------------------------------------------------------------ CE-first（回归锁：修复前后都必须通过）

    @Test
    fun `cancellation exception from the snapshot write of a successful run propagates`() = runTest {
        stubDownloadRun()
        val attempts = terminalWriteThrows(CancellationException("cancel-write"))
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
        assertEquals("cancel-write", thrown?.message)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertEquals(
            listOf(SyncOutcome(SyncOutcome.Status.SUCCESS), SyncOutcome(SyncOutcome.Status.CANCELLED)),
            attempts
        )
        coVerify(exactly = 0) { syncLogRepository.clearOldLogs() }
        assertTrue(bookkeepingFailureLogs().isEmpty())
    }

    @Test
    fun `cancellation exception from the snapshot write of a fatal run wins over the error`() = runTest {
        val client = stubDownloadRun()
        coEvery { client.downloadTo(any(), any(), any()) } throws OutOfMemoryError("oom-like")
        val attempts = terminalWriteThrows(CancellationException("cancel-write"))
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
        assertEquals("cancel-write", thrown?.message)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "UNKNOWN")), attempts)
        coVerify(exactly = 0) { syncLogRepository.log("SYNC", any(), any(), any(), any(), any()) }
        assertTrue(bookkeepingFailureLogs().isEmpty())
    }

    @Test
    fun `cancellation exception from the snapshot write of a preflight failure propagates`() = runTest {
        stubPreflight()
        val attempts = terminalWriteThrows(CancellationException("cancel-write"))
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
        assertEquals("cancel-write", thrown?.message)
        // 取消先于 FAILED 进度发布传播（与修复前一致）
        assertEquals(SyncPhase.IDLE, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "INSUFFICIENT_SPACE")), attempts)
        assertTrue(bookkeepingFailureLogs().isEmpty())
    }

    @Test
    fun `original cancellation wins when the CANCELLED snapshot write throws`() = runTest {
        val client = stubDownloadRun()
        coEvery { client.downloadTo(any(), any(), any()) } throws CancellationException("stop")
        val attempts = terminalWriteThrows(IOException("db"))
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
        assertEquals("stop", thrown?.message)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.CANCELLED)), attempts)
        assertTrue(bookkeepingFailureLogs().isEmpty())
    }

    private companion object {
        /** [SyncSafeLog.failure] 的操作标签前缀——测试与被测代码之间唯一的文本耦合。 */
        const val BOOKKEEPING_LOG_PREFIX = "lastSync bookkeeping failed"
    }
}

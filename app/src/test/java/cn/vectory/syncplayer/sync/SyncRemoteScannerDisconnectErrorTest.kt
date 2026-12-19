package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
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
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sol 第 9 轮（不变量 14）：收尾断开不得遮蔽正在传播的异常。
 *
 * 正在传播的异常（primary）是扫描体抛出的 `Error`、本次运行自己的 CancellationException，或 E8 簿记
 * 抛出的 CancellationException / `Error`；`finally` 里 `disconnect()` 再抛的任何异常都让位——挂为
 * primary 的 suppressed 后，primary 原样传播（`Error` 压过一切；没有 `Error` 时先到者优先）。
 * 修复前：扫描体的 `Error` 到达 `finally` 时没有被记入任何变量，断开抛出的 CancellationException 成为
 * 唯一逃出的异常；E8 簿记抛出的 `Error` 同理。
 *
 * 没有 primary 时行为不变：断开的 CancellationException / `Error` 原样传播（见末尾的回归锁）。
 *
 * Sol 第 10 轮批次 1（不变量 14）：三个入口的收尾与失败处理分支统一经 [CleanupBoundary] 合流。
 * E8 簿记抛出的普通异常挂在原扫描失败之下、原扫描失败继续传播；簿记抛出的 `Error` 或取消接任，
 * 原扫描失败挂为它的 suppressed（旧契约里原扫描失败丢失），见 [SyncRemoteScannerCleanupTest]。
 *
 * Sol 第 5 轮：失败诊断（E8 簿记之后的 ERROR 级日志）与失败结果的构造同在 [CleanupBoundary.handling] 内。
 * 修复前诊断在处理块之外运行，它抛出的异常直接逃出，原扫描失败连同错误码一起丢失。
 *
 * 夹具镜像 [SyncRemoteScannerDisconnectTest] 的私有夹具；那边已经贴着 detekt `LargeClass` 的上限，
 * 这一组单独成类。断言异常同一性（`assertSame`）与 suppressed 数组，不涉及任何用户文案。
 */
class SyncRemoteScannerDisconnectErrorTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val client = mockk<RemoteFileClient>(relaxed = true)
    private val storagePaths = mockk<StoragePaths>()
    private val context = mockk<android.content.Context>(relaxed = true)

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SFTP, host = "h", port = 22,
        username = "u", password = "p"
    )

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        every { storagePaths.toLocalRelativePath("videos", any()) } answers { secondArg() }
    }

    private fun remote(p: String, size: Long, mtime: Long) = RemoteFile(
        path = p, name = p.substringAfterLast('/'), isDirectory = false, size = size, lastModified = mtime
    )

    /** 带真实主键的本地行（A7 probe 以 local.id 定位 final，mock localItem 无 id 不可用）。 */
    private fun localRow(p: String = "A.mp4", size: Long = 1L, mtime: Long? = 5_000L, id: Long = 42L) = VideoItemEntity(
        id = id,
        syncRelationId = 1L,
        relativePath = p,
        fileName = p.substringAfterLast('/'),
        fileSize = size,
        remoteModifiedTime = mtime
    )

    private fun scannerWithProbe(
        probe: MediaFinalProbe,
        publisher: SyncProgressPublisher = SyncProgressPublisher(),
    ) = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher, probe
    )

    private fun constProbe(state: MediaProbeState) = MediaFinalProbe { _, _ -> state }

    /** 远端 A（已同步）/ B（新）+ 本地 A / C（远端已无）：两个计划都非空，才能逐字段比对。 */
    private fun stubPlannedPair() {
        stubBasics()
        coEvery { client.listFiles("/remote") } returns listOf(
            remote("A.mp4", 1L, 5_000L), remote("B.mp4", 2L, 6_000L)
        )
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("A.mp4", 1L, 5_000L, id = 42L), localRow("C.mp4", 3L, 5_000L, id = 43L)
        )
    }

    /** 回收站里一条已同步记录，远端同名文件版本一致 → DELETE_BOTH 候选。 */
    private fun stubTrashCandidate() {
        stubBasics()
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        coEvery { client.listFiles("/remote") } returns listOf(remote("a.mp4", 10L, 5_000L))
        coEvery { playbackRepository.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L))
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("a.mp4", 10L, 5_000L, id = 7L)
        )
    }

    private fun stubRootScan() {
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        coEvery { client.listFiles("/remote") } returns emptyList()
    }

    private fun rootScope() = PlanScope(
        DeleteEndpoint.from(source, "revision", relation),
        relationCreatedAt = 0L,
        defaultVolume = SyncVolumeTarget.INTERNAL,
        defaultDataset = null,
    )

    /** 本次运行已有正在传播的异常：断开失败不记日志，让位给它（suppressed 已经带上了断开异常）。 */
    private fun assertNoDisconnectWarning(label: String) {
        val logs = DebugLogger.snapshot().filter { it.message.startsWith("$label failed") }
        assertTrue(logs.toString(), logs.isEmpty())
    }

    private fun suppressedOf(thrown: Throwable): List<Throwable> = thrown.suppressed.toList()

    private suspend fun escapeOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    // ---- 扫描体抛 Error（修复前：finally 没有记下它，断开抛出的取消成为唯一逃出的异常）

    @Test
    fun `a scan body error wins over the cancellation raised by the disconnect`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        val error = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws error
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(disconnectCancellation), suppressedOf(error))
        // Error 不进入 E8（照常外抛，不被当成一次扫描失败）：失败汇总行不写。
        coVerify(exactly = 0) { syncLogRepository.log("SCAN", "", "FAILED", any(), any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        assertNoDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `a delete review body error wins over the cancellation raised by the disconnect`() = runTest {
        DebugLogger.clear()
        stubTrashCandidate()
        val error = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws error
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(disconnectCancellation), suppressedOf(error))
        coVerify(exactly = 1) { client.disconnect() }
        assertNoDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `a complete root block error wins over the cancellation raised by the disconnect`() = runTest {
        DebugLogger.clear()
        stubRootScan()
        val error = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf {
            scannerWithProbe(constProbe(MediaProbeState.VALID)).withCompleteRoot(rootScope()) { _ -> throw error }
        }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(disconnectCancellation), suppressedOf(error))
        coVerify(exactly = 1) { client.disconnect() }
        assertNoDisconnectWarning("MIRROR_REMOVAL disconnect")
    }

    // ---- E8 簿记抛 Error（修复前：嵌套 try 只接 CE，Error 未被记下）
    // 不变量 14（Sol 第 10 轮批次 1）之后的合流：Error 接任，原扫描失败挂在它下面（旧契约里原扫描
    // 失败丢失，suppressed 只有断开的取消），断开的取消按发生顺序追加在后面。

    @Test
    fun `a dry run bookkeeping error wins over the disconnect cancellation and keeps the scan failure`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        val bookkeepingError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("disconnect-ce")
        val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        coEvery { client.listFiles(any()) } throws scanFailure
        coEvery { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) } throws bookkeepingError
        coEvery { client.disconnect() } throws disconnectCancellation
        val publisher = SyncProgressPublisher()

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L) }

        assertSame(bookkeepingError, thrown)
        assertEquals(listOf<Throwable>(scanFailure, disconnectCancellation), suppressedOf(bookkeepingError))
        // 原扫描失败的错误码仍可从 suppressed 树里读到（不被簿记的 Error 替换掉）。
        val kept = suppressedOf(bookkeepingError).filterIsInstance<SyncException>().single()
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, kept.code)
        // E8 顺序不变：FAILED 进度先于汇总行发布；抛 Error 的正是汇总行这一次写入。
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        assertNoDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `a delete review bookkeeping error wins over the disconnect cancellation and keeps the scan failure`() =
        runTest {
            DebugLogger.clear()
            stubTrashCandidate()
            val bookkeepingError = OutOfMemoryError("oom-like")
            val disconnectCancellation = CancellationException("disconnect-ce")
            val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
            coEvery { client.listFiles(any()) } throws scanFailure
            // 进度发布是 E8 簿记的第一步：只有 FAILED 相位的写入抛 Error，SCANNING 照常。
            val publisher = mockk<SyncProgressPublisher>()
            every { publisher.value = any() } just runs
            every { publisher.value = match<SyncProgress> { it.phase == SyncPhase.FAILED } } throws bookkeepingError
            coEvery { client.disconnect() } throws disconnectCancellation

            val scanner = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher)
            val thrown = escapeOf { scanner.dryRunLocked(1L) }

            assertSame(bookkeepingError, thrown)
            assertEquals(listOf<Throwable>(scanFailure, disconnectCancellation), suppressedOf(bookkeepingError))
            // 原扫描失败的错误码仍可从 suppressed 树里读到（不被簿记的 Error 替换掉）。
            val kept = suppressedOf(bookkeepingError).filterIsInstance<SyncException>().single()
            assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, kept.code)
            coVerify(exactly = 1) { client.disconnect() }
            assertNoDisconnectWarning("SCAN disconnect")
        }

    // ---- 失败诊断自身逃出异常（E8 簿记之后的 ERROR 级日志）。修复前：诊断在失败处理块之外运行，
    // 它抛出的异常直接逃出，原扫描失败连同错误码一起丢失。

    /** 日志后端替身：INFO 照常，只有 ERROR 级写入抛出 [failure]；用完必须 `unmockkObject(DebugLogger)`。 */
    private fun stubFailingDiagnostic(failure: Throwable) {
        mockkObject(DebugLogger)
        every { DebugLogger.i(any(), any()) } just runs
        every { DebugLogger.e(any(), any(), any()) } throws failure
    }

    @Test
    fun `a dry run keeps its scan error code when the failure diagnostic fails`() = runTest {
        stubPlannedPair()
        val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        val diagnosticFailure = IllegalStateException("diagnostic")
        val disconnectCancellation = CancellationException("disconnect-ce")
        stubFailingDiagnostic(diagnosticFailure)
        try {
            coEvery { client.listFiles(any()) } throws scanFailure
            coEvery { client.disconnect() } throws disconnectCancellation
            val publisher = SyncProgressPublisher()

            val thrown = escapeOf {
                scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L)
            }

            assertSame(scanFailure, thrown)
            assertEquals(listOf<Throwable>(diagnosticFailure, disconnectCancellation), suppressedOf(scanFailure))
            // E8 顺序不变：FAILED 进度先于失败诊断。
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
            coVerify(exactly = 1) { client.disconnect() }
            // 有 primary 时收尾让位：不记断开 WARN。
            verify(exactly = 0) { DebugLogger.w(any(), any(), any()) }
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    @Test
    fun `a cancellation raised by the failure diagnostic takes over and keeps the scan failure`() = runTest {
        stubPlannedPair()
        val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        val diagnosticCancellation = CancellationException("diagnostic-ce")
        val disconnectCancellation = CancellationException("disconnect-ce")
        stubFailingDiagnostic(diagnosticCancellation)
        try {
            coEvery { client.listFiles(any()) } throws scanFailure
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = escapeOf {
                scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L)
            }

            assertSame(diagnosticCancellation, thrown)
            assertEquals(listOf<Throwable>(scanFailure, disconnectCancellation), suppressedOf(diagnosticCancellation))
            // 原扫描失败的错误码仍可从 suppressed 树里读到。
            val kept = suppressedOf(diagnosticCancellation).filterIsInstance<SyncException>().single()
            assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, kept.code)
            verify(exactly = 0) { DebugLogger.w(any(), any(), any()) }
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    @Test
    fun `an error raised by the failure diagnostic takes over and keeps the scan failure`() = runTest {
        stubPlannedPair()
        val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        val diagnosticError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("disconnect-ce")
        stubFailingDiagnostic(diagnosticError)
        try {
            coEvery { client.listFiles(any()) } throws scanFailure
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = escapeOf {
                scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L)
            }

            assertSame(diagnosticError, thrown)
            assertEquals(listOf<Throwable>(scanFailure, disconnectCancellation), suppressedOf(diagnosticError))
            val kept = suppressedOf(diagnosticError).filterIsInstance<SyncException>().single()
            assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, kept.code)
            coVerify(exactly = 1) { client.disconnect() }
            verify(exactly = 0) { DebugLogger.w(any(), any(), any()) }
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    // ---- 断开抛普通异常：有 primary 时同样让位（不记日志）

    @Test
    fun `a scan body error wins over the failure raised by the disconnect`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        val error = OutOfMemoryError("oom-like")
        val disconnectFailure = IllegalStateException("transport")
        coEvery { client.listFiles(any()) } throws error
        coEvery { client.disconnect() } throws disconnectFailure

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(disconnectFailure), suppressedOf(error))
        coVerify(exactly = 1) { client.disconnect() }
        assertNoDisconnectWarning("SCAN disconnect")
    }

    // ---- Error 压过一切：本次运行已取消、断开再抛 Error 时逃出的仍是 Error，取消挂为它的 suppressed

    @Test
    fun `the error raised by the disconnect outranks a cancelled dry run`() = runTest {
        stubPlannedPair()
        val cancellation = CancellationException("stop")
        val error = OutOfMemoryError("oom-like")
        coEvery { client.listFiles(any()) } throws cancellation
        coEvery { client.disconnect() } throws error

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(cancellation), suppressedOf(error))
    }

    @Test
    fun `the error raised by the disconnect outranks a cancelled complete root`() = runTest {
        stubRootScan()
        val cancellation = CancellationException("stop")
        val error = OutOfMemoryError("oom-like")
        coEvery { client.disconnect() } throws error

        val thrown = escapeOf {
            scannerWithProbe(constProbe(MediaProbeState.VALID)).withCompleteRoot(rootScope()) { _ ->
                throw cancellation
            }
        }

        assertSame(error, thrown)
        assertEquals(listOf<Throwable>(cancellation), suppressedOf(error))
    }

    @Test
    fun `the earlier error wins when both the scan body and the disconnect raise one`() = runTest {
        stubPlannedPair()
        val bodyError = OutOfMemoryError("oom-like")
        val disconnectError = LinkageError("linkage")
        coEvery { client.listFiles(any()) } throws bodyError
        coEvery { client.disconnect() } throws disconnectError

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(bodyError, thrown)
        assertEquals(listOf<Throwable>(disconnectError), suppressedOf(bodyError))
    }

    // ---- 回归锁：没有 primary 时断开的 Error 原样传播（修复前后都必须通过）

    @Test
    fun `an error from the client disconnect still escapes a successful dry run`() = runTest {
        stubPlannedPair()
        val error = OutOfMemoryError("oom-like")
        coEvery { client.disconnect() } throws error

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
        assertTrue(suppressedOf(error).isEmpty())
    }
}

package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.ScanStagingStore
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
import io.mockk.runs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 11f / ADR-029：扫描器三处 `finally` 里的收尾断开是 best-effort。
 *
 * 干跑（`dryRunLocked`，合并扫描同时产出镜像与回收站清理计划）与完整远端根扫描
 * （`withCompleteRoot`）的结果在进入 `finally` 之前已经定下，断开抛出的非取消异常只记一条安全日志
 * （SyncSafeLog：仅类名/码），不替换已定的返回值 / `scanError`。生产客户端的 `disconnect()` 自己
 * 吞掉 `Exception`，这里由桩直接抛出。取消语义不变：本次运行的取消优先传播，断开自身抛出的
 * CancellationException 原样传播。
 *
 * 双取消（不变量 14）：扫描体或 E8 簿记抛出取消之后，finally 里的断开再抛的任何异常
 * （含它自己的 CancellationException）都让位——逃出的是原始取消；此时不记断开失败日志
 * （与镜像清理同形）。
 *
 * 夹具镜像 `SyncRemoteScannerTest` 的私有夹具（两个计划都非空的配对、回收站候选、根扫描）：
 * 那边的夹具是私有的，且那个类已经贴着 detekt `LargeClass` 的上限，所以这一组单独成类。
 *
 * 用例分组：干跑——两条红用例（修复前：断开异常替换已构建的 `DryRunResult`）、一条取消红用例
 * （修复前：断开异常替换本次运行的取消）、一条 CE 回归锁；回收站清理计划扫描——同上；
 * `withCompleteRoot`——一条红用例（修复前：块结果被替换）、一条 CE 回归锁、一条取消优先回归锁
 * （回归锁修复前后都必须通过）；另有两条 Error 回归锁（取消之后断开抛 Error）。
 */
class SyncRemoteScannerDisconnectTest {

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
        every { storagePaths.toPathUnderBase(any(), any()) } answers { secondArg() }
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

    /** 显式注入探针的扫描器（生产接线后 SyncEngine 传入 store 背景实现）。 */
    private fun scannerWithProbe(
        probe: MediaFinalProbe,
        publisher: SyncProgressPublisher = SyncProgressPublisher(),
        batch: ScanStorageProbe? = null,
        staging: ScanStagingStore? = null,
    ) = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher, probe, batch, staging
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

    /** 断开失败的日志恰一条 WARN：含异常类名，不含底层 message（敏感红线）。 */
    private fun assertSingleDisconnectWarning(label: String) {
        val logs = DebugLogger.snapshot().filter { it.message.startsWith("$label failed") }
        assertEquals(logs.toString(), 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains("IllegalStateException"))
        assertFalse(logs.single().message.contains("transport"))
    }

    /** 本次运行已取消：断开失败不记日志，让位给原始取消（与镜像清理同形）。 */
    private fun assertNoDisconnectWarning(label: String) {
        val logs = DebugLogger.snapshot().filter { it.message.startsWith("$label failed") }
        assertTrue(logs.toString(), logs.isEmpty())
    }

    private suspend fun escapeOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    // ---- 红用例：修复前 finally 里裸调用的 disconnect() 异常逃出函数，替换已定的结果

    @Test
    fun `dry run keeps both plans when the client disconnect throws after a successful scan`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        val expected = scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L)

        coEvery { client.disconnect() } throws IllegalStateException("transport")
        val publisher = SyncProgressPublisher()
        val actual = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L)

        // 两个计划都非空，比对才有意义；data class equals 覆盖两计划 + error
        assertEquals(listOf("B.mp4"), expected.toDownload.map { it.relativePath })
        assertEquals(listOf("C.mp4"), expected.toDelete.map { it.relativePath })
        assertNull(actual.error)
        assertEquals(expected, actual)
        assertEquals(expected.evidence, actual.evidence)
        assertEquals(SyncPhase.CONFIRMING, publisher.value.phase)
        coVerify(exactly = 2) { client.disconnect() } // 两次干跑各断开一次
        assertSingleDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `dry run keeps its scan error when the client disconnect throws after a failed scan`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        coEvery { client.listFiles(any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        coEvery { client.disconnect() } throws IllegalStateException("transport")
        val publisher = SyncProgressPublisher()

        val result = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L)

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, result.error?.code)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
        // E8 顺序不变：两计划清空 → FAILED 进度 → SCAN FAILED 汇总行恰写一次
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
        assertSingleDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `delete review keeps its plan when the client disconnect throws after a successful scan`() = runTest {
        DebugLogger.clear()
        stubTrashCandidate()
        val expected = scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L)

        coEvery { client.disconnect() } throws IllegalStateException("transport")
        val publisher = SyncProgressPublisher()
        val actual = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L)

        assertEquals(listOf("a.mp4"), expected.toDeleteBoth.map { it.relativePath })
        assertNull(actual.error)
        assertEquals(expected, actual)
        assertEquals(expected.evidence, actual.evidence)
        assertEquals(SyncPhase.CONFIRMING, publisher.value.phase)
        coVerify(exactly = 2) { client.disconnect() }
        assertSingleDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `delete review keeps its scan error when the client disconnect throws after a failed scan`() = runTest {
        DebugLogger.clear()
        stubTrashCandidate()
        coEvery { client.listFiles(any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        coEvery { client.disconnect() } throws IllegalStateException("transport")
        val publisher = SyncProgressPublisher()

        val result = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher).dryRunLocked(1L)

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, result.error?.code)
        assertTrue(result.toDelete.isEmpty())
        assertTrue(result.toDeleteBoth.isEmpty())
        assertTrue(result.toDownload.isEmpty())
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        coVerify(exactly = 1) { client.disconnect() }
        assertSingleDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `complete root returns the block result when the client disconnect throws afterwards`() = runTest {
        DebugLogger.clear()
        stubRootScan()
        val sentinel = Any()
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val result = scannerWithProbe(constProbe(MediaProbeState.VALID))
            .withCompleteRoot(rootScope()) { _ -> sentinel }

        assertSame(sentinel, result)
        coVerify(exactly = 1) { client.disconnect() }
        assertSingleDisconnectWarning("MIRROR_REMOVAL disconnect")
    }

    // 红线 2：本次运行的取消优先传播，不被 finally 里的断开异常遮蔽（修复前被替换成断开异常）

    @Test
    fun `a cancelled dry run stays cancelled when the client disconnect throws`() = runTest {
        DebugLogger.clear()
        stubPlannedPair()
        val cancellation = CancellationException("stop")
        coEvery { client.listFiles(any()) } throws cancellation
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
        assertNoDisconnectWarning("SCAN disconnect")
    }

    @Test
    fun `a cancelled delete review stays cancelled when the client disconnect throws`() = runTest {
        DebugLogger.clear()
        stubTrashCandidate()
        val cancellation = CancellationException("stop")
        coEvery { client.listFiles(any()) } throws cancellation
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
        assertNoDisconnectWarning("SCAN disconnect")
    }

    // ---- 双取消（不变量 14）：扫描体与收尾断开各抛一个 CancellationException 时，
    // 逃出函数的必须是**原始**那一个（修复前：finally 未传入运行的取消，
    // 逃出的是断开抛出的 CE）。

    @Test
    fun `a cancelled dry run keeps its original cancellation over the one raised by the disconnect`() = runTest {
        stubPlannedPair()
        val cancellation = CancellationException("stop")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws cancellation
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a cancelled delete review keeps its original cancellation over the one raised by the disconnect`() = runTest {
        stubTrashCandidate()
        val cancellation = CancellationException("stop")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws cancellation
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
        coVerify(exactly = 1) { client.disconnect() }
    }

    // 取消来自 E8 簿记（扫描体抛普通异常之后）时效果相同：同一边界，原始取消优先。

    @Test
    fun `a dry run cancelled by failure bookkeeping keeps that cancellation over the disconnect one`() = runTest {
        stubPlannedPair()
        val bookkeepingCancellation = CancellationException("bookkeeping-ce")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        coEvery { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) } throws bookkeepingCancellation
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(bookkeepingCancellation, thrown)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a delete review cancelled while publishing failure keeps that cancellation`() = runTest {
        stubTrashCandidate()
        val bookkeepingCancellation = CancellationException("bookkeeping-ce")
        val disconnectCancellation = CancellationException("disconnect-ce")
        coEvery { client.listFiles(any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
        // 进度发布是 E8 簿记的第一步：只有 FAILED 相位的写入抛取消，SCANNING 照常。
        val publisher = mockk<SyncProgressPublisher>()
        every { publisher.value = any() } just runs
        every { publisher.value = match<SyncProgress> { it.phase == SyncPhase.FAILED } } throws bookkeepingCancellation
        coEvery { client.disconnect() } throws disconnectCancellation

        val scanner = scannerWithProbe(constProbe(MediaProbeState.VALID), publisher)
        val thrown = escapeOf { scanner.dryRunLocked(1L) }

        assertSame(bookkeepingCancellation, thrown)
        coVerify(exactly = 1) { client.disconnect() }
    }

    // Error 回归锁：运行已取消、断开再抛 Error 时，逃出的仍是 Error（不被取消替换）。

    @Test
    fun `an error from the client disconnect still escapes a cancelled dry run`() = runTest {
        stubPlannedPair()
        coEvery { client.listFiles(any()) } throws CancellationException("stop")
        val error = OutOfMemoryError("oom-like")
        coEvery { client.disconnect() } throws error

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
    }

    @Test
    fun `an error from the client disconnect still escapes a cancelled delete review`() = runTest {
        stubTrashCandidate()
        coEvery { client.listFiles(any()) } throws CancellationException("stop")
        val error = OutOfMemoryError("oom-like")
        coEvery { client.disconnect() } throws error

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(error, thrown)
    }

    // ---- 钉子：CE 语义不变（修复前后都应通过）

    @Test
    fun `cancellation exception from the client disconnect propagates out of the dry run`() = runTest {
        stubPlannedPair()
        val cancellation = CancellationException("disconnect-ce")
        coEvery { client.disconnect() } throws cancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
    }

    @Test
    fun `cancellation exception from the client disconnect propagates out of the delete review`() = runTest {
        stubTrashCandidate()
        val cancellation = CancellationException("disconnect-ce")
        coEvery { client.disconnect() } throws cancellation

        val thrown = escapeOf { scannerWithProbe(constProbe(MediaProbeState.VALID)).dryRunLocked(1L) }

        assertSame(cancellation, thrown)
    }

    @Test
    fun `cancellation exception from the client disconnect propagates out of the complete root`() = runTest {
        stubRootScan()
        val cancellation = CancellationException("disconnect-ce")
        coEvery { client.disconnect() } throws cancellation

        val thrown = escapeOf {
            scannerWithProbe(constProbe(MediaProbeState.VALID)).withCompleteRoot(rootScope()) { _ -> Unit }
        }

        assertSame(cancellation, thrown)
    }

    @Test
    fun `run cancellation wins over a client disconnect failure in the complete root`() = runTest {
        stubRootScan()
        val cancellation = CancellationException("stop")
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val thrown = escapeOf {
            scannerWithProbe(constProbe(MediaProbeState.VALID)).withCompleteRoot(rootScope()) { _ ->
                throw cancellation
            }
        }

        assertSame(cancellation, thrown)
    }

}

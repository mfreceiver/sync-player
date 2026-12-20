package cn.vectory.syncplayer.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.ScanStagingStore
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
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
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import cn.vectory.syncplayer.sync.smb.SmbFileClient
import cn.vectory.syncplayer.sync.smb.SmbFileFactory
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import jcifs.smb.SmbFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files

/**
 * S5: 扫描阶段不带 [SyncException] 的普通异常统一归一化为 [SyncErrorCode.SCAN_INCOMPLETE]，
 * 已结构化的建连 / 认证 / 路径错误保持原码，不进重试白名单，E8 守卫与取消 / Error 语义不变。
 *
 * 仅断言错误码、资源 ID、计划为空、调用次数与异常同一性，不断言用户可见文案。
 */
class SyncRemoteScannerScanIncompleteTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val storagePaths = mockk<StoragePaths>()
    private val context = mockk<Context>(relaxed = true)
    private val authorizations = spyk(DeleteAuthorizations())

    private val smbRelation = SyncRelation(
        id = 1L, name = "smb-rel", syncSourceId = 10L, remotePath = "/media/movies", localBasePath = "videos"
    )
    private val smbSource = SyncSource(
        id = 10L, name = "smb-src", protocol = SyncProtocol.SMB, host = "host", port = 445,
        username = "u", password = "p"
    )
    private val sftpRelation = SyncRelation(
        id = 2L, name = "sftp-rel", syncSourceId = 20L, remotePath = "/remote", localBasePath = "videos"
    )
    private val sftpSource = SyncSource(
        id = 20L, name = "sftp-src", protocol = SyncProtocol.SFTP, host = "host", port = 22,
        username = "u", password = "p"
    )

    private var tempDir: File? = null

    @Before
    fun setUp() {
        DebugLogger.clear()
        tempDir = Files.createTempDirectory("s5-scan-incomplete-").toFile()
        every { context.filesDir } returns tempDir
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        every { storagePaths.toLocalRelativePath("videos", any()) } answers { "videos/${secondArg<String>()}" }
        every { storagePaths.toPathUnderBase("videos", any()) } answers {
            secondArg<String>().removePrefix("videos/")
        }
        coEvery { syncRelationRepository.getById(1L) } returns smbRelation
        coEvery { syncSourceRepository.getById(10L) } returns smbSource
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (smbSource to "rev-1")
        coEvery { syncRelationRepository.getById(2L) } returns sftpRelation
        coEvery { syncSourceRepository.getById(20L) } returns sftpSource
        coEvery { syncSourceRepository.getByIdWithRevision(20L) } returns (sftpSource to "rev-1")
    }

    @After
    fun tearDown() {
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun scanner(
        publisher: SyncProgressPublisher = SyncProgressPublisher(),
        staging: ScanStagingStore? = null,
    ): SyncRemoteScanner = SyncRemoteScanner(
        syncRelationRepository = syncRelationRepository,
        syncSourceRepository = syncSourceRepository,
        videoRepository = videoRepository,
        playbackRepository = playbackRepository,
        syncLogRepository = syncLogRepository,
        remoteFileClientFactory = clientFactory,
        storagePaths = storagePaths,
        context = context,
        progressPublisher = publisher,
        localFinalProbe = MediaFinalProbe { _, _ -> MediaProbeState.VALID },
        scanStaging = staging,
        deleteAuthorizations = authorizations,
    )

    private fun localVideo(id: Long = 1L, relPath: String = "videos/keep.mp4") = VideoItemEntity(
        id = id,
        syncRelationId = 1L,
        relativePath = relPath,
        fileName = relPath.substringAfterLast('/'),
        fileSize = 128L,
        remoteModifiedTime = 5_000L,
        storageState = "READY",
    )

    private fun smbScope(): PlanScope = PlanScope(
        endpoint = DeleteEndpoint.from(smbSource, "rev-1", smbRelation),
        relationCreatedAt = 0L,
        defaultVolume = SyncVolumeTarget.INTERNAL,
        defaultDataset = null,
    )

    private fun stubRealSmbClient(
        testScope: TestScope,
        onRootDir: (SmbFile) -> Unit,
    ): SmbFileClient {
        stubNetworkOk()
        val smbFactory = mockk<SmbFileFactory>()
        val rootDir = mockk<SmbFile>(relaxed = true)
        every { smbFactory.create("smb://host/media/movies/", any()) } returns rootDir
        every { rootDir.exists() } returns true
        every { rootDir.isDirectory } returns true
        onRootDir(rootDir)
        val client = SmbFileClient(
            context,
            smbFileFactory = smbFactory,
            ioDispatcher = StandardTestDispatcher(testScope.testScheduler),
        )
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        return client
    }

    private fun stubRealSftpClient(
        testScope: TestScope,
        onSftp: (SFTPClient) -> Unit,
    ): SftpFileClient {
        stubNetworkOk()
        val sshClient = mockk<SSHClient>(relaxed = true)
        val sftpClient = mockk<SFTPClient>(relaxed = true)
        every { sshClient.newSFTPClient() } returns sftpClient
        onSftp(sftpClient)
        val client = SftpFileClient(
            context,
            sshClientFactory = { sshClient },
            ioDispatcher = StandardTestDispatcher(testScope.testScheduler),
        )
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        return client
    }

    // =========================================================================
    // S5 红测（撤掉修复时以下 7 条必须在断言处失败，修复后全部通过）
    // =========================================================================

    @Test
    fun `S5 SMB mid-scan IOException maps dryRunLocked to SCAN_INCOMPLETE with empty E8 plans`() = runTest {
        stubRealSmbClient(this) { rootDir ->
            val subDir = mockk<SmbFile>(relaxed = true)
            every { subDir.name } returns "part2/"
            every { subDir.isDirectory } returns true
            every { subDir.listFiles() } throws IOException("mid-scan reset")
            every { rootDir.listFiles() } returns arrayOf(subDir)
        }
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localVideo())
        val publisher = SyncProgressPublisher()

        val result = scanner(publisher).dryRunLocked(1L)

        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, result.error?.code)
        assertEquals(SyncOperation.SCAN, result.error?.operation)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        verify(exactly = 1) { context.getString(R.string.sync_error_scan_incomplete) }
        verify(exactly = 0) { context.getString(R.string.sync_error_unknown) }
        coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
        val errorLogs = DebugLogger.snapshot().filter { it.level == DebugLogger.Level.ERROR }
        assertEquals(1, errorLogs.size)
        assertTrue(errorLogs.single().message.contains("code=SCAN_INCOMPLETE"))
        assertFalse(errorLogs.single().message.contains("mid-scan reset"))
    }

    @Test
    fun `S5 SFTP mid-scan IOException maps batched dryRunLocked to SCAN_INCOMPLETE and marks staging failed`() =
        runTest {
            val fileEntry = mockk<RemoteResourceInfo>(relaxed = true) {
                every { name } returns "first.mp4"
                every { isDirectory } returns false
                every { isRegularFile } returns true
                every { attributes } returns mockk<FileAttributes>(relaxed = true) {
                    every { size } returns 256L
                    every { mtime } returns 10L
                }
            }
            val subDirEntry = mockk<RemoteResourceInfo>(relaxed = true) {
                every { name } returns "sub"
                every { isDirectory } returns true
                every { isRegularFile } returns false
            }
            stubRealSftpClient(this) { sftp ->
                every { sftp.stat("/remote") } returns
                    FileAttributes.Builder().withType(FileMode.Type.DIRECTORY).build()
                every { sftp.ls("/remote") } returns listOf(fileEntry, subDirEntry)
                every { sftp.ls("/remote/sub") } throws IOException("sftp stream closed")
            }
            val staging = mockk<ScanStagingStore>(relaxed = true)
            coEvery { staging.openScan(2L) } returns 42L
            coEvery { videoRepository.getBySyncRelationId(2L) } returns listOf(localVideo(id = 2L))
            val publisher = SyncProgressPublisher()

            val result = scanner(publisher, staging).dryRunLocked(2L)

            assertEquals(SyncErrorCode.SCAN_INCOMPLETE, result.error?.code)
            assertEquals(SyncOperation.SCAN, result.error?.operation)
            assertTrue(result.toDownload.isEmpty())
            assertTrue(result.toDelete.isEmpty())
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            coVerify(exactly = 1) { staging.markFailed(42L) }
            coVerify(exactly = 0) { staging.markComplete(any()) }
            verify(exactly = 1) { context.getString(R.string.sync_error_scan_incomplete) }
            coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
        }

    @Test
    fun `S5 mid-scan SocketTimeoutException maps dryRunLocked result and scan log to SCAN_INCOMPLETE`() = runTest {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.listFiles("/media/movies") } throws SocketTimeoutException("read timed out")
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localVideo())

        val result = scanner().dryRunLocked(1L)

        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, result.error?.code)
        assertEquals(SyncOperation.SCAN, result.error?.operation)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
        verify(exactly = 1) { context.getString(R.string.sync_error_scan_incomplete) }
        verify(exactly = 0) { context.getString(R.string.error_connection_timeout_generic) }
        verify(exactly = 0) { context.getString(R.string.sync_error_unknown) }
    }

    @Test
    fun `S5 staging appendEntries IOException maps dryRunLocked to SCAN_INCOMPLETE`() = runTest {
        val batched = mockk<SmbFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns batched
        coEvery { batched.scanFiles("/media/movies", any()) } coAnswers {
            val onBatch = secondArg<suspend (List<RemoteFile>) -> Unit>()
            onBatch(listOf(RemoteFile("a.mp4", "a.mp4", false, 100L, 5_000L)))
        }
        val staging = mockk<ScanStagingStore>(relaxed = true)
        coEvery { staging.openScan(1L) } returns 99L
        coEvery { staging.appendEntries(99L, any()) } throws IOException("staging write error")
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localVideo())

        val result = scanner(staging = staging).dryRunLocked(1L)

        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, result.error?.code)
        assertEquals(SyncOperation.SCAN, result.error?.operation)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
        coVerify(exactly = 1) { staging.markFailed(99L) }
        coVerify(exactly = 0) { staging.markComplete(any()) }
    }

    @Test
    fun `S5 SMB mid-scan IOException maps delete review and dryRunDelete to SCAN_INCOMPLETE and clears auth`() =
        runTest {
            stubRealSmbClient(this) { rootDir ->
                every { rootDir.listFiles() } throws IOException("broken pipe")
            }
            val trashed = localVideo()
            coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(trashed)
            coEvery { playbackRepository.getTrashed() } returns listOf(
                PlaybackRecordEntity(videoItemId = trashed.id, isTrashed = true)
            )
            val publisher = SyncProgressPublisher()

            val review = scanner(publisher).dryRunLocked(1L)

            assertEquals(SyncErrorCode.SCAN_INCOMPLETE, review.error?.code)
            assertEquals(SyncOperation.SCAN, review.error?.operation)
            assertTrue(review.toDownload.isEmpty())
            assertTrue(review.toDelete.isEmpty())
            assertTrue(review.toDeleteBoth.isEmpty())
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            verify(atLeast = 2) { authorizations.clear() }
            verify(exactly = 1) { context.getString(R.string.sync_error_scan_incomplete) }
            verify(exactly = 0) { context.getString(R.string.sync_error_unknown) }
        }

    @Test
    fun `S5 withCompleteRoot mid-scan IOException throws structured SCAN_INCOMPLETE without invoking block`() =
        runTest {
            val client = mockk<RemoteFileClient>(relaxed = true)
            every { clientFactory.create(SyncProtocol.SMB) } returns client
            coEvery { client.listFiles("/media/movies") } throws IOException("mid-scan drop")
            var blockCalled = false

            val thrown = runCatching {
                scanner().withCompleteRoot(smbScope()) { blockCalled = true }
            }.exceptionOrNull()

            assertTrue("expected SyncException, got ${thrown?.javaClass}", thrown is SyncException)
            assertEquals(SyncErrorCode.SCAN_INCOMPLETE, (thrown as SyncException).code)
            assertEquals(SyncOperation.SCAN, thrown.operation)
            assertFalse(blockCalled)
            coVerify(exactly = 1) { client.disconnect() }
        }

    @Test
    fun `S5 RunKey mirror removal tail scan IOException records SCAN_INCOMPLETE instead of UNKNOWN`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = mockk<PendingSyncActionDao>(relaxed = true)
        var persisted = emptyList<PendingSyncActionEntity>()
        var nextRowId = 0L
        coEvery { pending.replaceForRelation(1L, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { row -> row.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1L) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1L) } coAnswers { persisted = emptyList() }
        val port = mockk<SyncStoragePort>(relaxed = true)
        val client = mockk<SmbFileClient>(relaxed = true)
        val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
        val relation = SyncRelation(1L, "r", 10L, "/", "")
        coEvery { syncRelationRepository.getById(1L) } returns relation
        val local = localVideo(id = 7L, relPath = "a.mp4")
        val snap = (classifyRemovalRef(local, null) as RefResolution.Ready).snapshot
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(local)
        coEvery { port.probeFinalized(local.id, local.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(local.id) } returns RefResolution.Ready(snap)
        every { port.isVolumeAvailable(local.volumeId) } returns true
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        // ADR-052：远端仍有一个已同步的媒体（根索引非空），本地行才可被证明缺席。
        coEvery { client.listFiles("/") } returns listOf(keptRemote)
        coEvery { videoRepository.getBySyncRelationId(1) } returns listOf(local, keptLocal)
        coEvery { port.probeFinalized(keptLocal.id, keptLocal.fileSize) } returns MediaProbeState.VALID
        // 引擎的完整扫描走批量端口 scanFiles，这里转发到上面的 listFiles 桩。
        val engine = SyncEngine(
            syncSourceRepository, syncRelationRepository, videoRepository, playbackRepository,
            syncLogRepository, mockk(relaxed = true), mockk(relaxed = true),
            pending, factory, StoragePaths(mockk(relaxed = true)), context, dispatcher, port,
        )
        val review = engine.dryRunReview(1L)
        val key = RunKey(1L)
        val task = PendingSyncTask(1L, "r", "", review.toDownload, review.toDelete).apply {
            runKey = key
            confirmedPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review.evidence), review.toDelete)
        }
        engine.setPendingTask(task)
        coEvery { client.listFiles("/") } throws IOException("tail scan drop")

        assertFalse(engine.consumeAndExecute(key).second)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, receipt.counts.code)
        assertEquals(1, receipt.counts.held)
        assertEquals(0, receipt.counts.done)
        coVerify(exactly = 0) {
            port.removeConfirmedFiles(any())
            port.removeLocalFiles(any(), any())
            videoRepository.deleteMediaRecord(any())
        }
    }

    // =========================================================================
    // 对照与回归锁（修复前后均应通过）
    // =========================================================================

    @Test
    fun `control structured connect and path errors keep original codes across scanner entries`() = runTest {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.CONNECT)

        val dry = scanner().dryRunLocked(1L)
        val rootThrown = runCatching { scanner().withCompleteRoot(smbScope()) { Unit } }.exceptionOrNull()

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, dry.error?.code)
        assertEquals(SyncOperation.CONNECT, dry.error?.operation)
        assertTrue(dry.toDownload.isEmpty() && dry.toDelete.isEmpty() && dry.toDeleteBoth.isEmpty())
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (rootThrown as? SyncException)?.code)
        verify(exactly = 1) { context.getString(R.string.sync_error_authentication_failed) }
        verify(exactly = 0) { context.getString(R.string.sync_error_scan_incomplete) }

        stubRealSmbClient(this) { rootDir ->
            every { rootDir.exists() } returnsMany listOf(true, false)
        }
        val missingPath = scanner().dryRunLocked(1L)
        assertEquals(SyncErrorCode.PATH_NOT_FOUND, missingPath.error?.code)
        assertTrue(
            missingPath.toDownload.isEmpty() && missingPath.toDelete.isEmpty() &&
                missingPath.toDeleteBoth.isEmpty()
        )
    }

    @Test
    fun `control CancellationException propagates and Error escapes across scanner entries`() = runTest {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        val ce = CancellationException("cancel-scan")
        coEvery { client.listFiles("/media/movies") } throws ce

        assertSame(ce, runCatching { scanner().dryRunLocked(1L) }.exceptionOrNull())
        assertSame(ce, runCatching { scanner().withCompleteRoot(smbScope()) { Unit } }.exceptionOrNull())

        val oom = OutOfMemoryError("scan-oom")
        coEvery { client.listFiles("/media/movies") } throws oom

        assertSame(oom, runCatching { scanner().dryRunLocked(1L) }.exceptionOrNull())
        assertSame(oom, runCatching { scanner().withCompleteRoot(smbScope()) { Unit } }.exceptionOrNull())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `control SCAN_INCOMPLETE is excluded from SyncDownloadPipeline connect retry whitelist`() = runTest {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
        val store = mockk<MediaFileStore>(relaxed = true)
        every { store.usableSpace() } returns Long.MAX_VALUE
        val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
        val storagePort = LegacySyncStoragePort(storeLazy, videoRepository)
        val publisher = SyncProgressPublisher()
        val deleteExecutor = SyncDeleteExecutor(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, clientFactory, storagePaths, context, publisher, storagePort,
        )
        val pipeline = SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, mockk<VideoMetadataExtractor>(relaxed = true),
            mockk<ImageMetadataExtractor>(relaxed = true),
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            storagePort = storagePort,
        )

        val result = pipeline.executeSyncLocked(
            1L, listOf(SyncAction(SyncActionType.DOWNLOAD, "f.mp4", 100L, 0L)), emptyList()
        )

        assertFalse(result)
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 0) { client.downloadTo(any(), any(), any()) }
        assertEquals(0L, testScheduler.currentTime)
    }
}

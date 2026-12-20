package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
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
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Engine-level cancellation regression tests (CQ-001, Phase 1).
 *
 * These drive [SyncEngine] end-to-end with a REAL [SftpFileClient] (via the
 * sshClientFactory seam — only the SSHJ layer is mocked). When the coroutine is
 * cancelled while an SSHJ blocking call is in flight and that call then completes with
 * a NORMAL IOException, the transport must surface CancellationException — the engine
 * must NOT classify the run as FAILED: no PARTIAL_FAILED/FAILED terminal phase, no
 * failed-status sync log entry, and the lastSync record (F02: structured outcome) is
 * CANCELLED — never success, never failure.
 *
 * Asserts on exception types, phases, and call counts only — never on message text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransportCancellationRegressionTest {

    private val context = mockk<android.content.Context>(relaxed = true)
    private val videoRepository = mockk<VideoRepository>()
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val pendingSyncActionDao = mockk<PendingSyncActionDao>()
    private val remoteFileClientFactory = mockk<RemoteFileClientFactory>()
    private val storagePaths = mockk<StoragePaths>()
    private val videoMetadataExtractor = mockk<VideoMetadataExtractor>()
    private val imageMetadataExtractor = mockk<ImageMetadataExtractor>()
    private val mediaFileStoreLazy = mockk<Lazy<MediaFileStore>>()
    private val mediaFileStore = mockk<MediaFileStore>()

    private val sshClient = mockk<net.schmizz.sshj.SSHClient>(relaxed = true)
    private val sftpClient = mockk<net.schmizz.sshj.sftp.SFTPClient>(relaxed = true) {
        // ADR-052: the scan first re-checks that the scan root is a directory.
        every { stat(any()) } returns net.schmizz.sshj.sftp.FileAttributes.Builder()
            .withType(net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY).build()
    }
    private val sftpFileClient = SftpFileClient(context, sshClientFactory = { sshClient })

    private lateinit var syncEngine: SyncEngine
    private val testDispatcher = StandardTestDispatcher()
    private var tempDir: java.io.File? = null

    private val relation = mockk<SyncRelation>()
    private val source = SyncSource(
        id = 10L,
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p"
    )

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        tempDir = java.nio.file.Files.createTempDirectory("transport-cancel-test-").toFile()
        every { context.filesDir } returns tempDir
        stubNetworkOk()
        every { relation.id } returns 1L
        every { relation.syncSourceId } returns 10L
        every { relation.remotePath } returns "/remote"
        every { relation.localBasePath } returns "/local"
        every { relation.name } returns "rel"
        every { relation.createdAt } returns 1L
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { sshClient.newSFTPClient() } returns sftpClient
        every { remoteFileClientFactory.create(SyncProtocol.SFTP) } returns sftpFileClient
        syncEngine = SyncEngine(
            syncSourceRepository = syncSourceRepository,
            syncRelationRepository = syncRelationRepository,
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            syncLogRepository = syncLogRepository,
            videoMetadataExtractor = videoMetadataExtractor,
            imageMetadataExtractor = imageMetadataExtractor,
            pendingSyncActionDao = pendingSyncActionDao,
            remoteFileClientFactory = remoteFileClientFactory,
            storagePaths = storagePaths,
            storagePortCtor = LegacySyncStoragePort(mediaFileStoreLazy, videoRepository),
            context = context
        )
    }

    @org.junit.After
    fun tearDown() {
        kotlinx.coroutines.Dispatchers.resetMain()
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun stubNetworkOk() {
        val cm = mockk<android.net.ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<android.net.NetworkCapabilities>()
        every { context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    /**
     * Runs [block] in a child coroutine of a fresh [Job]; waits until the blocking seam
     * signals [started], cancels the parent job, releases the seam via [release], and
     * returns the terminal Throwable (null if [block] completed normally).
     *
     * try/finally guarantees the seam is always released and the job always cancelled
     * (no leaks, no hung threads) even if the start signal times out; the terminal
     * wait is bounded to 10s. Uses a structured scope on Dispatchers.Default —
     * no GlobalScope.
     */
    private fun awaitTerminalAfterCancel(
        started: CountDownLatch,
        release: CountDownLatch,
        block: suspend () -> Unit
    ): Throwable? {
        val parentJob = Job()
        val terminal = CompletableDeferred<Throwable?>()
        val scope = CoroutineScope(parentJob + Dispatchers.Default)
        try {
            scope.launch {
                try {
                    block()
                    terminal.complete(null)
                } catch (t: Throwable) {
                    terminal.completeExceptionally(t)
                }
            }
            assertTrue("blocking seam never signalled start", started.await(10, TimeUnit.SECONDS))
            parentJob.cancel()
        } finally {
            release.countDown()
            parentJob.cancel()
        }
        return try {
            runBlocking { withTimeout(10_000) { terminal.await() } }
            null
        } catch (t: Throwable) {
            if (t is TimeoutCancellationException) {
                throw AssertionError("terminal never arrived within 10s", t)
            }
            t
        }
    }

    private fun assertCancelled(t: Throwable?) {
        assertTrue(
            "expected CancellationException but was ${t?.javaClass}",
            t is CancellationException
        )
    }

    @Test
    fun `dryRun cancelled mid-scan terminates as CancellationException without deeper scan or FAILED`() = runTest {
        val dirA = mockk<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        val dirB = mockk<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        every { dirA.name } returns "dirA"
        every { dirA.isDirectory } returns true
        every { dirB.name } returns "dirB"
        every { dirB.isDirectory } returns true
        val dirBLsCalls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sftpClient.ls("/remote") } returns listOf(dirA)
        every { sftpClient.ls("/remote/dirA") } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            listOf(dirB)
        }
        every { sftpClient.ls("/remote/dirB") } answers {
            dirBLsCalls.incrementAndGet()
            emptyList<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        }
        coEvery { videoRepository.getBySyncRelationId(1L) } returns emptyList()
        every { storagePaths.toLocalRelativePath(any(), any()) } returns "dirB"

        val terminal = awaitTerminalAfterCancel(started, release) { syncEngine.dryRun(1L) }

        assertCancelled(terminal)
        // The directory whose parent scan straddled the cancellation must never be scanned.
        assertEquals(0, dirBLsCalls.get())
        assertTrue(syncEngine.progress.value.phase != SyncPhase.FAILED)
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
        coVerify(exactly = 0) {
            syncLogRepository.log(action = any(), relativePath = any(), status = "FAILED", dryRun = any(), fileSize = any(), errorMessage = any())
        }
    }

    private fun stubRemoteDeleteFile() {
        val file = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        every { file.size } returns 10L
        every { file.mtime } returns 5L
        every { file.type } returns net.schmizz.sshj.sftp.FileMode.Type.REGULAR
        every { file.has(any()) } returns true
        val directory = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        every { directory.type } returns net.schmizz.sshj.sftp.FileMode.Type.DIRECTORY
        val entry = mockk<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        every { entry.name } returns "b.mp4"
        every { entry.isDirectory } returns false
        every { entry.isRegularFile } returns true
        every { entry.attributes } returns file
        every { sftpClient.ls("/remote") } returns listOf(entry)
        every { sftpClient.lstat("/remote/b.mp4") } returns file
        // 隔离根下的目录（`<runId>`、`<runId>/lane-<n>`）答成目录，已隔离开的文件（更深一层）答成原文件属性。
        every { sftpClient.lstat(match { it.startsWith("/remote/.sync-player-quarantine/") }) } answers {
            if (quarantineEntryDepth(firstArg()) <= 2) directory else file
        }
        every { sftpClient.lstat("/remote/.sync-player-quarantine") } returns directory
    }

    /** 相对隔离根的深度：`<runId>` = 1、`<runId>/lane-<n>` = 2、`<runId>/lane-<n>/<scanId>-<uuid>` = 3。 */
    private fun quarantineEntryDepth(path: String): Int =
        path.removePrefix("/remote/.sync-player-quarantine/").count { it == '/' } + 1

    @Test
    fun `changed object after rename is retained and original path is never removed`() = runTest {
        stubRemoteDeleteFile()
        val replaced = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        every { replaced.type } returns net.schmizz.sshj.sftp.FileMode.Type.REGULAR
        every { replaced.has(any()) } returns true
        every { replaced.size } returns 11L
        every { sftpClient.lstat(match { it.startsWith("/remote/.sync-player-quarantine/") }) } returns replaced
        sftpFileClient.connect(source, "/remote")

        val error = runCatching {
            sftpFileClient.quarantineAndDelete("b.mp4", RemoteDownloadVersion(10L, 5000L), "scan") { true }
        }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, error.code)
        io.mockk.verify(exactly = 1) { sftpClient.rename("/remote/b.mp4", any()) }
        io.mockk.verify(exactly = 0) { sftpClient.rm(any()) }
    }

    private fun stubPendingActionDaoForCancelTest() {
        val persisted = mutableListOf<cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity>()
        var nextPendingId = 0L
        coEvery { pendingSyncActionDao.replaceForRelation(1L, any()) } coAnswers {
            persisted.clear()
            persisted.addAll(
                secondArg<List<cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity>>()
                    .map { row -> row.copy(id = ++nextPendingId) }
            )
        }
        coEvery { pendingSyncActionDao.getByRelationId(1L) } coAnswers { persisted.toList() }
        coEvery { pendingSyncActionDao.deleteByRelationId(1L) } coAnswers { persisted.clear() }
        coEvery { pendingSyncActionDao.markRunning(1L) } coAnswers {
            val updated = persisted.map { r -> if (r.status == "PENDING") r.copy(status = "RUNNING") else r }
            persisted.clear()
            persisted.addAll(updated)
        }
        coEvery { pendingSyncActionDao.markCancelled(1L) } coAnswers {
            val updated = persisted.map { r -> if (r.status == "RUNNING") r.copy(status = "CANCELLED") else r }
            persisted.clear()
            persisted.addAll(updated)
        }
    }

    @Test
    fun `executeDelete cancelled mid-remote-delete records CANCELLED and never reports FAILED`() = runTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { storagePaths.toPathUnderBase(any(), any()) } returns "b.mp4"
        val row = VideoItemEntity(
            id = 7L, syncRelationId = 1L, relativePath = "b.mp4", fileName = "b.mp4",
            fileSize = 10L, remoteModifiedTime = 5000L,
        )
        val playback = PlaybackRecordEntity(videoItemId = 7L, isTrashed = true)
        every { storagePaths.toLocalRelativePath(any(), "b.mp4") } returns "b.mp4"
        coEvery { videoRepository.getById(row.id) } returns row
        coEvery { videoRepository.getByRelativePathAndRelationId("b.mp4", 1L) } returns row
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(row)
        coEvery { playbackRepository.getTrashed() } returns listOf(playback)
        coEvery { playbackRepository.getByVideoId(7L) } returns playback
        // 合并扫描（阶段 2）：DELETE_BOTH 候选必须先过本地 final 探针，IO_ERROR 会触发 E8 清空计划。
        // 本用例只验证远端删除中途取消，final 探针必须成功。
        every { mediaFileStoreLazy.get() } returns mediaFileStore
        coEvery { mediaFileStore.probeFinalized(7L, 10L) } returns MediaProbeState.VALID
        stubRemoteDeleteFile()
        every { sftpClient.rm(any()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("simulated transport teardown")
        }
        stubPendingActionDaoForCancelTest()
        val review = syncEngine.dryRunReview(1L)
        assertEquals(1, review.toDeleteBoth.size)
        val key = RunKey(1L)
        val task = PendingSyncTask(1L, "rel", "/local", emptyList(), emptyList(), review.toDeleteBoth).also {
            it.runKey = key
            it.confirmedPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review.evidence), review.toDeleteBoth)
        }
        syncEngine.setPendingTask(task)

        val terminal = awaitTerminalAfterCancel(started, release) {
            syncEngine.consumeAndExecute(key)
        }

        assertCancelled(terminal)
        val phase = syncEngine.progress.value.phase
        assertTrue("unexpected terminal phase $phase", phase != SyncPhase.FAILED && phase != SyncPhase.PARTIAL_FAILED)
        // F02: 取消经 NonCancellable 有界收尾点记录 CANCELLED 终态（CE 仍原样传播）；
        // 绝不写成功、绝不写失败。
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, withArg { it.status == SyncOutcome.Status.CANCELLED })
        }
        coVerify(exactly = 0) {
            syncLogRepository.log(action = any(), relativePath = any(), status = "FAILED", dryRun = any(), fileSize = any(), errorMessage = any())
        }
    }
}

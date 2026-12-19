package cn.vectory.syncplayer.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Regression test for CQ-001: stale `assignedId` after attempt-1 placeholder deletion.
 *
 * When a NEW file download fails transiently on attempt 1, cleanUpAttempt deletes the
 * placeholder row. `assignedId` must be reset to 0L so attempt 2 recreates the placeholder row,
 * avoiding the false STORAGE_ERROR / deletion of the finalized file.
 */
class SyncDownloadPipelineRetryTest {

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

    private fun dlAction(name: String = "f.mp4") = SyncAction(SyncActionType.DOWNLOAD, name, 1000L, 0L)

    private val rows = LinkedHashMap<Long, VideoItemEntity>()
    private val nextId = AtomicLong(1L)
    private val storeCalls = CopyOnWriteArrayList<String>()

    private fun stubBasics() {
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
        coEvery { store.openWriteSink(any(), any()) } coAnswers {
            storeCalls.add("openSink:${firstArg<Long>()}")
            mockk<OutputStream>(relaxed = true)
        }
        coEvery { store.finalize(any()) } coAnswers {
            storeCalls.add("finalize:${firstArg<Long>()}")
            true
        }
        coEvery { store.delete(any()) } coAnswers {
            storeCalls.add("delete:${firstArg<Long>()}")
            true
        }
        coEvery { store.cancel(any()) } coAnswers {
            storeCalls.add("cancel:${firstArg<Long>()}")
        }
        coEvery { store.verifyReadable(any<Long>(), any<Long>()) } coAnswers {
            storeCalls.add("verify:${firstArg<Long>()}")
        }
        // Stateful fake video repository: NEW file (no existing row); upsert assigns fresh ids.
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } coAnswers {
            rows.values.firstOrNull { it.relativePath == firstArg<String>() }
        }
        coEvery { videoRepository.getById(any()) } coAnswers { rows[firstArg<Long>()] }
        coEvery { videoRepository.upsert(any()) } coAnswers {
            val e = firstArg<VideoItemEntity>()
            if (e.id == 0L) {
                val id = nextId.getAndIncrement()
                rows[id] = e.copy(id = id)
                id
            } else {
                rows[e.id] = e
                e.id
            }
        }
        // A1: fake 列提交——行存在改 3 列返回 1；行消失返回 0（不复活）
        coEvery { videoRepository.updateSyncMetadata(any(), any(), any(), any()) } coAnswers {
            val id = firstArg<Long>()
            val row = rows[id] ?: return@coAnswers 0
            rows[id] = row.copy(
                fileSize = secondArg(),
                remoteModifiedTime = thirdArg(),
                dateSynced = arg(3),
            )
            1
        }
        coEvery { videoRepository.deleteById(any()) } coAnswers { rows.remove(firstArg<Long>()) }
    }

    private fun stubFlakyClient(transientFailures: Int): RemoteFileClient {
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        val downloadCalls = AtomicInteger(0)
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            if (downloadCalls.incrementAndGet() <= transientFailures) {
                throw SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
            }
            true
        }
        return client
    }

    @Test
    fun `in-run retry of new file after transient failure succeeds and never deletes committed file`() = runTest {
        stubBasics()
        stubFlakyClient(transientFailures = 1)

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue("sync must succeed when retry attempt 2 completes the transfer", result)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(1, publisher.value.completedFiles)
        coVerify(exactly = 0) { store.delete(any()) }
        coVerify(exactly = 1) { store.finalize(2L) }
        coVerify(exactly = 1) { store.verifyReadable(2L, 1000L) }
        assertEquals(1, rows.size)
        assertEquals(1000L, rows[2L]?.fileSize)
    }

    @Test
    fun `in-run retry of new file succeeds after two transient failures`() = runTest {
        stubBasics()
        stubFlakyClient(transientFailures = 2)

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue("sync must succeed on attempt 3 after 2 transient failures", result)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(1, publisher.value.completedFiles)
        coVerify(exactly = 0) { store.delete(any()) }
        coVerify(exactly = 1) { store.finalize(3L) }
        assertEquals(1, rows.size)
        assertEquals(1000L, rows[3L]?.fileSize)
    }

    @Test
    fun `retry succeeds when reconnect encounters transient failure before succeeding`() = runTest {
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client

        // First download fails with transient error, triggering retry attempt 2 with reconnect
        coEvery { client.downloadTo(any(), any(), any()) } throws
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4") andThen true

        // Reconnect behavior:
        // 1st connect is initial (succeeds)
        // 2nd connect is attempt 2 first try (throws transient NETWORK_UNAVAILABLE)
        // 3rd connect is attempt 2 retry via connectWithRetry (succeeds)
        val connectCalls = AtomicInteger(0)
        coEvery { client.connect(any(), any()) } coAnswers {
            val call = connectCalls.incrementAndGet()
            if (call == 2) {
                throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DOWNLOAD)
            }
        }

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue("sync must succeed when reconnect succeeds after transient failure", result)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(1, publisher.value.completedFiles)
        coVerify(exactly = 0) { store.delete(any()) }
        coVerify(exactly = 1) { store.finalize(2L) }
        assertEquals(1, rows.size)
        assertEquals(1000L, rows[2L]?.fileSize)
    }

    // ---------------------------------------------------------------------
    // 重试白名单：AUTHENTICATION_FAILED 等终态码绝不重试
    //  - 传输失败（downloadTo）：终态码恰 1 次 attempt，无重连、无第二次开写、零退避等待。
    //  - 建连失败（connect）：终态码恰 1 次 connect，不进入下载，不先 disconnect 再试。
    //  - E5 重试前重连遇到终态码：立即上抛、重连不重试，整条 action 只计一次失败。
    //  - 瞬态码按白名单重试且次数精确（3 次上限，线性退避 1s + 2s）。
    //  - DELETE_LOCAL 前置于 DOWNLOAD：镜像清理先完成，后续下载失败仍归 PARTIAL_FAILED；未确认时扣住为 held。
    // ---------------------------------------------------------------------

    /**
     * 以测试调度器作为 pipeline 的 IO dispatcher：重试退避 `delay(1000L * attempt)` 走虚拟时间，
     * 不真实休眠，且可直接断言退避时长（`testScheduler.currentTime`）。
     * 管线与它的测试端口共用同一个 dispatcher 实例：两个实例会给存储操作增加派发交错与取消窗口。
     */
    private fun TestScope.virtualTimePipeline(): SyncDownloadPipeline {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            ioDispatcher = dispatcher,
            storagePort = LegacySyncStoragePort(storeLazy, videoRepository, ioDispatcher = dispatcher),
        )
    }

    /** 下载传输恒以 [e] 失败的 client（建连正常）。 */
    private fun downloadFailingWith(e: Exception): RemoteFileClient =
        mockk<RemoteFileClient>(relaxed = true).also { client ->
            every { clientFactory.create(SyncProtocol.SMB) } returns client
            coEvery { client.downloadTo(any(), any(), any()) } throws e
        }

    /** 终态码：恰一次 attempt，无重连、无第二次开写、零退避等待。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.checkTerminalDownloadCodeNotRetried(code: SyncErrorCode) {
        stubBasics()
        val client = downloadFailingWith(SyncException(code, SyncOperation.DOWNLOAD, path = "f.mp4"))

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 1) { store.openWriteSink(any(), any()) }
        coVerify(exactly = 0) { store.finalize(any()) }
        assertEquals("终态码不进入退避等待", 0L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(0, publisher.value.completedFiles)
        assertEquals(1, publisher.value.totalFiles)
    }

    @Test
    fun `authentication failure during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.AUTHENTICATION_FAILED)
    }

    @Test
    fun `access denied during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.ACCESS_DENIED)
    }

    @Test
    fun `path not found during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.PATH_NOT_FOUND)
    }

    @Test
    fun `insufficient space during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.INSUFFICIENT_SPACE)
    }

    @Test
    fun `storage unavailable during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.STORAGE_UNAVAILABLE)
    }

    @Test
    fun `finalize failure during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.FINALIZE_FAILED)
    }

    @Test
    fun `host key mismatch during transfer is never retried`() = runTest {
        checkTerminalDownloadCodeNotRetried(SyncErrorCode.HOST_KEY_MISMATCH)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `host key mismatch on initial connect is never retried`() = runTest {
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.HOST_KEY_MISMATCH, SyncOperation.CONNECT)

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        // 被阻止的连接不重试：connect 仍只有初始那一次，零退避等待，占位行尚未创建。
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 0) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 0) { store.openWriteSink(any(), any()) }
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `host key mismatch on reconnect is not retried and counts a single failure`() = runTest {
        stubBasics()
        val client = downloadFailingWith(
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        )
        // 首次建连成功；attempt 1 瞬态失败触发 E5 重连，重连时服务器已换成未知主机密钥。
        val connects = AtomicInteger(0)
        coEvery { client.connect(any(), any()) } coAnswers {
            if (connects.incrementAndGet() >= 2) {
                throw SyncException(SyncErrorCode.HOST_KEY_MISMATCH, SyncOperation.CONNECT)
            }
        }

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        // 初始 1 次 + 失败的重连 1 次；重连不重试（否则会再 delay/connect）。
        coVerify(exactly = 2) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        assertEquals(1000L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(0, publisher.value.completedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `control unknown connect failure is retried within the connect budget`() = runTest {
        // 对照组（改前改后都必须绿）：UNKNOWN 在重试白名单里会被重试。换钥在改判前落的正是
        // UNKNOWN——这条对照把「专属错误码 + 不进白名单」的必要性钉成可执行的断言。
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT)

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        coVerify(exactly = 3) { client.connect(any(), any()) }
        assertEquals(3000L, testScheduler.currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a rejected host key is not retried by the lane when it comes from the real SFTP client`() = runTest {
        // 端到端穿过真实的 SftpFileClient 分类（不直接抛 SyncException）：改判前换钥落在 UNKNOWN，
        // 而 UNKNOWN 在白名单里——被阻止的连接会被自动重试。上面三条直接抛码的用例在改判前后
        // 都绿，只是回归守卫；这一条才是「被阻止的连接不自动重试」的红测。
        stubBasics()
        coEvery { syncSourceRepository.getById(10L) } returns SyncSource(
            id = 10L, name = "s", protocol = SyncProtocol.SFTP, host = "h", port = 22,
            username = "u", password = "p"
        )
        val trustDir = java.nio.file.Files.createTempDirectory("s1-host-key-").toFile()
        try {
            every { context.filesDir } returns trustDir
            val connectivity = mockk<ConnectivityManager>()
            val network = mockk<Network>()
            val capabilities = mockk<NetworkCapabilities>()
            every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivity
            every { connectivity.activeNetwork } returns network
            every { connectivity.getNetworkCapabilities(network) } returns capabilities
            every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
            val sshClient = mockk<net.schmizz.sshj.SSHClient>(relaxed = true)
            every { clientFactory.create(SyncProtocol.SFTP) } returns SftpFileClient(
                context,
                sshClientFactory = { sshClient },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            val verifier = io.mockk.slot<net.schmizz.sshj.transport.verification.HostKeyVerifier>()
            every { sshClient.addHostKeyVerifier(capture(verifier)) } answers { }
            val generator = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
            val first = generator.generateKeyPair().public
            val second = generator.generateKeyPair().public
            every { sshClient.connect(any<String>(), any<Int>()) } answers {
                check(verifier.captured.verify("h", 22, first))
                check(!verifier.captured.verify("h", 22, second))
                throw net.schmizz.sshj.transport.TransportException(
                    net.schmizz.sshj.common.DisconnectReason.HOST_KEY_NOT_VERIFIABLE
                )
            }

            val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

            assertFalse(result)
            // 重试次数为 0：握手只发生一次，零退避等待，从未进入下载。
            verify(exactly = 1) { sshClient.connect(any<String>(), any<Int>()) }
            verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
            coVerify(exactly = 0) { store.openWriteSink(any(), any()) }
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
            assertEquals(1, publisher.value.failedFiles)
        } finally {
            trustDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication failure on initial connect is never retried`() = runTest {
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.CONNECT)

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        // 终态码立即上抛：不重连（connect 仍只有初始那一次）、不进入下载，占位行也尚未创建。
        // disconnect / client 工厂次数属于客户端生命周期细节（Stage 8 拆分后可能调整），不在此绑定。
        coVerify(exactly = 1) { client.connect(any(), any()) }
        coVerify(exactly = 0) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 0) { store.openWriteSink(any(), any()) }
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `authentication failure on reconnect is not retried and counts a single failure`() = runTest {
        stubBasics()
        val client = downloadFailingWith(
            SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        )
        // 首次建连成功；attempt 1 瞬态失败触发 E5 重连，重连时认证已被吊销。
        val connects = AtomicInteger(0)
        coEvery { client.connect(any(), any()) } coAnswers {
            if (connects.incrementAndGet() >= 2) {
                throw SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.CONNECT)
            }
        }

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        // 初始 1 次 + 失败的重连 1 次；重连不重试（否则会再 delay/connect）。
        coVerify(exactly = 2) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 1) { store.openWriteSink(any(), any()) }
        // 只有 attempt 1 之后的一次退避；重连失败不再等待。
        assertEquals(1000L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(0, publisher.value.completedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `transient transfer failure exhausts exactly three attempts with linear backoff`() = runTest {
        stubBasics()
        val client = downloadFailingWith(SyncException(SyncErrorCode.TIMEOUT, SyncOperation.DOWNLOAD, path = "f.mp4"))

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        coVerify(exactly = 3) { client.downloadTo(any(), any(), any()) }
        // 初始 1 次 + 每次重试前重连 2 次。
        coVerify(exactly = 3) { client.connect(any(), any()) }
        coVerify(exactly = 3) { store.openWriteSink(any(), any()) }
        coVerify(exactly = 3) { store.cancel(any()) }
        coVerify(exactly = 0) { store.finalize(any()) }
        // delay(1000 * 1) + delay(1000 * 2)：第 3 次失败后不再等待。
        assertEquals(3000L, testScheduler.currentTime)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(0, publisher.value.completedFiles)
        // 每次 attempt 的占位行都已回滚。
        assertTrue(rows.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `transient connect failure is retried within its own budget and then succeeds`() = runTest {
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.downloadTo(any(), any(), any()) } returns true
        val connects = AtomicInteger(0)
        coEvery { client.connect(any(), any()) } coAnswers {
            if (connects.incrementAndGet() <= 2) {
                throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT)
            }
        }

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue(result)
        coVerify(exactly = 3) { client.connect(any(), any()) }
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 1) { store.openWriteSink(any(), any()) }
        assertEquals(3000L, testScheduler.currentTime)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(1, publisher.value.completedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `transient connect failure exhausts its budget without ever downloading`() = runTest {
        stubBasics()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.TIMEOUT, SyncOperation.CONNECT)

        val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertFalse(result)
        coVerify(exactly = 3) { client.connect(any(), any()) }
        coVerify(exactly = 0) { client.downloadTo(any(), any(), any()) }
        coVerify(exactly = 0) { store.openWriteSink(any(), any()) }
        assertEquals(3000L, testScheduler.currentTime)
        assertEquals(1, publisher.value.failedFiles)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `S13 connection refused at connect step is retried within its own budget without ever downloading`() =
        runTest {
            stubBasics()
            val client = mockk<RemoteFileClient>(relaxed = true)
            every { clientFactory.create(SyncProtocol.SMB) } returns client
            coEvery { client.connect(any(), any()) } throws
                SyncException(SyncErrorCode.CONNECTION_REFUSED, SyncOperation.CONNECT)

            val result = virtualTimePipeline().executeSyncLocked(1L, listOf(dlAction()), emptyList())

            assertFalse(result)
            coVerify(exactly = 3) { client.connect(any(), any()) }
            coVerify(exactly = 0) { client.downloadTo(any(), any(), any()) }
            coVerify(exactly = 0) { store.openWriteSink(any(), any()) }
            assertEquals(3000L, testScheduler.currentTime)
            assertEquals(1, publisher.value.failedFiles)
        }

    @Test
    fun `mirror removal runs before download and download failure preserves completed removal`() = runTest {
        stubBasics()
        val events = mutableListOf<String>()
        val client = mockk<RemoteFileClient>(relaxed = true)
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.downloadTo(any(), any(), any()) } coAnswers {
            events.add("DOWNLOAD")
            throw SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        }
        val counts = mutableListOf<RunCounts>()

        val result = virtualTimePipeline().executeSyncLocked(
            relationId = 1L,
            toDownload = listOf(dlAction()),
            toDelete = listOf(dlAction("a.mp4")),
            removeMirrorCopies = { removals ->
                events.add("DELETE_LOCAL")
                removals.done = 1
            },
            publishCounts = { counts.add(it) },
        )

        assertFalse(result)
        assertEquals(listOf("DELETE_LOCAL", "DOWNLOAD"), events)
        val expected = RunCounts(done = 1, held = 0, failed = 1, uncertain = 0, notStarted = 0, code = null)
        assertEquals(expected, counts.single())
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        assertEquals(2, publisher.value.totalFiles)
        assertEquals(1, publisher.value.completedFiles)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
    }

    @Test
    fun `unconfirmed mirror removal stays held when download fails`() = runTest {
        stubBasics()
        val client = downloadFailingWith(
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
        )
        val counts = mutableListOf<RunCounts>()

        val result = virtualTimePipeline().executeSyncLocked(
            relationId = 1L,
            toDownload = listOf(dlAction()),
            toDelete = listOf(dlAction("a.mp4")),
            removeMirrorCopies = null,
            publishCounts = { counts.add(it) },
        )

        assertFalse(result)
        val expected = RunCounts(done = 0, held = 1, failed = 1, uncertain = 0, notStarted = 0, code = null)
        assertEquals(expected, counts.single())
        coVerify(exactly = 1) { client.downloadTo(any(), any(), any()) }
        assertEquals(2, publisher.value.totalFiles)
        assertEquals(0, publisher.value.completedFiles)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
    }
}

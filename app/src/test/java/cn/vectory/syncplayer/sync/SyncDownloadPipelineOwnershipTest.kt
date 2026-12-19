package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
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
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * 下载 lane 对 client 的所有权登记（`SyncDownloadPipeline.abortedRetryDisconnects`）。
 *
 * 工厂契约（[RemoteFileClientFactory]）只要求每次 create 返回新对象，并不禁止「值相等」的实现。登记簿若按
 * equals / hashCode 查找，同一轮里两条 lane 各自拿到、值相等的两个 client 就会共用一条登记：A 建连瞬态失败后
 * 登记并停在重连前的断开里，B 正常传完退出时取走的是 A 的登记——B 不会被关闭，而 A 那次断开已经是它的最后
 * 释放，lane 退出又对它 close 一次。登记簿必须按引用身份比较。
 *
 * 夹具同 SyncDownloadPipelineCleanupTest（多 lane 用例走内部卷，lanes = MAX_CONCURRENCY）；client 用自带的
 * 最小替身 [EqualClient]。断言的是各实例的调用次数、逃出异常的身份与进度终态，不断言用户文案。
 */
class SyncDownloadPipelineOwnershipTest {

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

    /** 一轮下载的可观测结果：逃出管线的异常（null = 正常返回）与进度终态。 */
    private class RunObservation(val escaped: Throwable?, val progress: SyncProgress)

    /** 内部卷多 lane（lanes = MAX_CONCURRENCY）；管线与其存储端口共用测试调度器。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.runOnLanes(vararg files: String): RunObservation {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = LegacySyncStoragePort(storeLazy, videoRepository, ioDispatcher = dispatcher)
        val publisher = SyncProgressPublisher()
        val pipeline = SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            ioDispatcher = dispatcher, storagePort = port
        )
        val actions = files.map { SyncAction(SyncActionType.DOWNLOAD, it, 1000L, 0L) }
        val escaped = runCatching { pipeline.executeSyncLocked(1L, actions, emptyList()) }.exceptionOrNull()
        return RunObservation(escaped, publisher.value)
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    @Test
    fun `equal but distinct lane clients keep their own release obligations`() = runTest {
        stubDownloadRun()
        val aParked = CompletableDeferred<Unit>()
        val bClosed = CompletableDeferred<Unit>()
        val disconnectCancellation = CancellationException("disconnect")
        // A：建连瞬态失败 → 登记后停在重连前的断开里；等 B 的 lane 退出后再以 CE 收场。
        val a = EqualClient(
            key = "same",
            onConnect = { throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT) },
            onDisconnect = {
                aParked.complete(Unit)
                // 超时只是兜底：B 被漏关时让泄漏表现为下面的计数断言，而不是挂死。
                withTimeoutOrNull(B_LANE_EXIT_TIMEOUT_MS) { bClosed.await() }
                throw disconnectCancellation
            },
        )
        // B：等 A 登记完毕才建连，随后正常传完、由 lane 退出关闭——无论哪条 lane 先拿到哪个实例。
        val b = EqualClient(
            key = "same",
            onConnect = { aParked.await() },
            onClose = { bClosed.complete(Unit) },
        )
        every { clientFactory.create(SyncProtocol.SMB) } returnsMany listOf(a, b)

        val actual = runOnLanes("f.mp4", "g.mp4")

        // B 正常传完退出：close 恰一次——它的 lane 退出不会取走 A 的登记。
        val calls = "calls(connect/disconnect/close) A=${a.snapshot()} B=${b.snapshot()}"
        assertEquals(calls, 1, b.connectCalls.get())
        assertEquals(calls, 0, b.disconnectCalls.get())
        assertEquals(calls, 1, b.closeCalls.get())
        // A：重连前那次断开恰一次；登记被自己的 lane 退出取走，出口对它 close 零次。
        assertEquals(calls, 1, a.disconnectCalls.get())
        assertEquals(calls, 0, a.closeCalls.get())
        assertSame(disconnectCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress.phase)
        assertFalse(actual.progress.isRunning)
    }

    private companion object {
        /** 等 B 的 lane 退出的虚拟时间上限：正常剧本里 B 的 close 立即放行，走不到超时。 */
        const val B_LANE_EXIT_TIMEOUT_MS = 5_000L
    }
}

/**
 * 值相等的最小替身：[key] 相同的两个实例 equals / hashCode 相同，引用身份各自独立。
 * 各回调默认成功，用例按剧本注入；只数调用次数。
 */
private class EqualClient(
    private val key: String,
    private val onConnect: suspend () -> Unit = {},
    private val onDisconnect: suspend () -> Unit = {},
    private val onClose: suspend () -> Unit = {},
) : RemoteFileClient {
    val connectCalls = AtomicInteger()
    val disconnectCalls = AtomicInteger()
    val closeCalls = AtomicInteger()

    fun snapshot(): String = "${connectCalls.get()}/${disconnectCalls.get()}/${closeCalls.get()}"

    override suspend fun connect(source: SyncSource, remotePath: String) {
        connectCalls.incrementAndGet()
        onConnect()
    }

    override suspend fun disconnect() {
        disconnectCalls.incrementAndGet()
        onDisconnect()
    }

    override suspend fun close() {
        closeCalls.incrementAndGet()
        onClose()
    }

    override suspend fun testConnection(source: SyncSource, remotePath: String): Boolean = true

    override suspend fun listFiles(path: String): List<RemoteFile> = emptyList()

    override suspend fun listDirectories(path: String): List<RemoteFile> = emptyList()

    override suspend fun downloadTo(
        remotePath: String,
        sink: OutputStream,
        onProgress: ((transferred: Long, total: Long) -> Unit)?,
    ): Boolean = true

    override suspend fun deleteFile(remotePath: String): Boolean = true

    override fun equals(other: Any?): Boolean = other is EqualClient && other.key == key

    override fun hashCode(): Int = key.hashCode()
}

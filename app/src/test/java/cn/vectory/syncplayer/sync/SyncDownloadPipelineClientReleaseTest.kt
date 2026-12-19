package cn.vectory.syncplayer.sync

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
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载 lane 对客户端的四处收尾（lane 出口关闭、失败动作的丢弃断开、两个重连点的断开）一经开始就必须做完。
 * `RemoteFileClient` 允许挂起的 close / disconnect 没有约定实现必须自己屏蔽取消，而收尾可能在**已经取消的 Job**
 * 下运行：逐文件动作交上 CE 时工作循环先取消 worker scope、再走到 lane 出口；底层调用也可能在协程已被取消之后
 * 才以普通异常收场。在已取消的 Job 里第一个真实挂起点就抛 CE，挂在挂起之后的释放永远执行不到。
 *
 * 夹具与 [SyncDownloadPipelineCleanupTest] 相同（单 lane 用例走外部卷，lanes = 1，管线与存储端口共用测试调度器）。
 * client 用手写的 [SuspendingClient]：挂起一律是真实挂起（`delay(…)`），释放计数挂在挂起之后——只有收尾做到了
 * 挂起之后，计数才会增加。
 *
 * 断言的是释放计数、异常类别与对象身份、cause / suppressed 图无环、进度终态、计数与 client 调用次数；不断言用户文案。
 *
 * 判活用例（恢复业务之前的检查点）：收尾断开在 NonCancellable 里做完之后正常回到已取消的 lane，协程框架不会再主动
 * 抛 CE——取消若落在断开期间，断开之后的重连 / 下一文件照样开始。这些用例在断开入口或提交后的审计里取消，
 * 断言取消在恢复业务之前交付（不再建连、不再解析下一项），lane 以注入的取消收场，整轮终态仍是 CANCELLED。
 */
class SyncDownloadPipelineClientReleaseTest {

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

    /**
     * 关系 / 源 / 本地路径与成功写路径（占位行 → finalize → 列提交）。
     * [onPathResolved] 在每次本地路径解析之后回调（参数 = 动作的相对路径）。
     */
    private fun stubDownloadRun(onPathResolved: (relativePath: String) -> Unit = {}) {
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
            onPathResolved(rel)
            if (base.isNotEmpty()) "$base/$rel" else rel
        }
        every { store.usableSpace() } returns Long.MAX_VALUE
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns null
        coEvery { store.openWriteSink(any(), any()) } returns mockk<OutputStream>(relaxed = true)
        coEvery { store.finalize(any()) } returns true
        coEvery { videoRepository.updateSyncMetadata(any(), any(), any(), any()) } returns 1
    }

    /** 让工厂每次都给出同一个 client。 */
    private fun useClient(client: RemoteFileClient) {
        every { clientFactory.create(SyncProtocol.SMB) } returns client
    }

    /**
     * 会挂起的 client：close / disconnect 是真实的 suspend 函数，挂起是真实挂起（`delay`），释放计数挂在挂起之后。
     * 已取消的 Job 在第一个挂起点就抛 CE——收尾被打断时释放执行不到，计数停在 0。
     * 其余成员与既有夹具一样交给 relaxed mock。
     */
    private class SuspendingClient(
        private val onConnect: suspend () -> Unit = {},
        private val onDownload: suspend (remotePath: String) -> Boolean = { true },
        private val onDisconnect: suspend () -> Unit = {},
    ) : RemoteFileClient by mockk<RemoteFileClient>(relaxed = true) {
        val closeCalls = AtomicInteger()
        val closeReleases = AtomicInteger()
        val connectCalls = AtomicInteger()
        val disconnectCalls = AtomicInteger()
        val disconnectReleases = AtomicInteger()
        val downloadCalls = AtomicInteger()

        override suspend fun connect(source: SyncSource, remotePath: String) {
            connectCalls.incrementAndGet()
            onConnect()
        }

        override suspend fun disconnect() {
            disconnectCalls.incrementAndGet()
            onDisconnect()
            delay(1)
            disconnectReleases.incrementAndGet()
        }

        override suspend fun close() {
            closeCalls.incrementAndGet()
            delay(1)
            closeReleases.incrementAndGet()
        }

        override suspend fun downloadTo(
            remotePath: String,
            sink: OutputStream,
            onProgress: ((transferred: Long, total: Long) -> Unit)?,
        ): Boolean {
            downloadCalls.incrementAndGet()
            return onDownload(remotePath)
        }
    }

    /** 只取消本 lane 的用例用：首次 connect 时记下 lane 的 Job 与它的完成原因。 */
    private class LaneIdentity {
        private val job = AtomicReference<Job>()
        val completionCause = AtomicReference<Throwable?>()

        /** 每次建连都调用；只有首次建连登记（lane 的 Job 在一条 lane 的生命周期内不变）。 */
        suspend fun onConnect() {
            if (job.compareAndSet(null, currentCoroutineContext()[Job])) {
                checkNotNull(job.get()).invokeOnCompletion { cause -> completionCause.set(cause) }
            }
        }

        fun cancel(cause: CancellationException) {
            checkNotNull(job.get()).cancel(cause)
        }
    }

    /** 注入给 lane 的取消：专用实例，按对象身份核对它原样传到入口。 */
    private class LaneCancellation : CancellationException("lane cancelling")

    /** 外部卷：runVolume 只开 1 条 lane。 */
    private class SingleLanePort(base: SyncStoragePort) : SyncStoragePort by base {
        override fun isExternalVolume(volumeId: String) = true
    }

    /** 一轮下载的可观测结果：逃出管线的异常（null = 正常返回）、进度终态、RunCounts。 */
    private class RunObservation(val result: Boolean, val escaped: Throwable?, val progress: SyncPhase) {
        var counts: List<RunCounts> = emptyList()
    }

    /** 管线与其存储端口共用测试调度器——确定性的。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.lanePipeline(publisher: SyncProgressPublisher): SyncDownloadPipeline {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lanes = LegacySyncStoragePort(storeLazy, videoRepository, ioDispatcher = dispatcher)
        return SyncDownloadPipeline(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
            clientFactory, storagePaths, context, publisher, deleteExecutor,
            ioDispatcher = dispatcher, storagePort = SingleLanePort(lanes)
        )
    }

    /**
     * 在单 lane 上跑一轮下载，记下逃出 `executeSyncLocked` 的异常、进度终态与 RunCounts。
     * 运行本轮下载的协程经 [onRunner] 交给用例：用例可以让底层调用在收场前取消它（lane 随之取消），
     * 模拟「协程已被取消、底层调用才以普通异常收场」。
     * [awaitRunner] 在 [onRunner] 之后等待运行协程结束，默认直接 join；用例可以按名字改它在运行途中介入
     * （例如让 lane 停进某个退避之后再取消）。它排在 [onRunner] 之前：尾随 lambda 仍然交给 [onRunner]。
     */
    private suspend fun TestScope.runOnSingleLane(
        vararg files: String,
        awaitRunner: suspend (Job) -> Unit = { it.join() },
        onRunner: (Job) -> Unit = {},
    ): RunObservation {
        val counts = mutableListOf<RunCounts>()
        val publisher = SyncProgressPublisher()
        var outcome: Result<Boolean>? = null
        val runner = launch {
            outcome = runCatching {
                lanePipeline(publisher).executeSyncLocked(
                    1L, files.map { SyncAction(SyncActionType.DOWNLOAD, it, 1000L, 0L) }, emptyList(),
                    publishCounts = { counts.add(it) }
                )
            }
        }
        onRunner(runner)
        awaitRunner(runner)
        val (result, escaped) = checkNotNull(outcome).fold({ it to null }, { false to it })
        return RunObservation(result, escaped, publisher.value.phase).also { it.counts = counts.toList() }
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    /**
     * 沿 cause 与 suppressed 遍历异常图，按对象身份判重：成环时返回再次访问到的那个节点，否则 null。
     * 遍历有界（至多 [limit] 个节点）：无环的图必然在界内走完。
     */
    private fun cycleIn(vararg roots: Throwable?, limit: Int = 256): Throwable? {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque<Throwable>().apply { roots.filterNotNull().forEach(::addLast) }
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!seen.add(current)) return current
            check(seen.size <= limit) { "exception graph exceeds $limit nodes" }
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
        return null
    }

    // ------------------------------------------------- lane 出口关闭：工作循环交上 CE 之后

    @Test
    fun `work cancellation still lets the lane close release the client`() = runTest {
        stubDownloadRun()
        val workCancellation = CancellationException("work")
        val client = SuspendingClient(onDownload = { throw workCancellation })
        useClient(client)

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        // 早取消同时取消了本 lane：出口关闭仍要做到挂起之后。
        assertEquals(1, client.closeReleases.get())
        assertSame(workCancellation, unwrap(checkNotNull(actual.escaped)))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(notStarted = 2)), actual.counts)
        assertEquals(1, client.closeCalls.get())
        assertEquals(0, client.disconnectCalls.get())
    }

    @Test
    fun `failure handler cancellation still lets the lane close release the client`() = runTest {
        stubDownloadRun()
        val businessFailure = SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        val handlerCancellation = CancellationException("diagnostic")
        val client = SuspendingClient(onDownload = { throw businessFailure })
        useClient(client)
        // 失败处理块（诊断）抛 CE：它不经过 downloadOne 的 CE 补偿分支。
        mockkObject(DebugLogger)
        every { DebugLogger.w(any(), any(), any()) } throws handlerCancellation
        try {
            val actual = runOnSingleLane("f.mp4", "g.mp4")

            assertEquals(1, client.closeReleases.get())
            assertSame(handlerCancellation, unwrap(checkNotNull(actual.escaped)))
            // 业务失败仍挂在处理器 CE 下面，关闭不再往它上面追加任何东西。
            assertEquals(listOf<Throwable>(businessFailure), handlerCancellation.suppressed.toList())
            assertEquals(SyncPhase.CANCELLED, actual.progress)
            assertEquals(listOf(RunCounts(failed = 1, notStarted = 1)), actual.counts)
            assertEquals(1, client.closeCalls.get())
            // 处理块没有正常返回：没有丢弃断开。
            assertEquals(0, client.disconnectCalls.get())
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    @Test
    fun `cancellation inherited at the lane close leaves no cycle in the exception graph`() = runTest {
        stubDownloadRun()
        val workCancellation = CancellationException("work")
        val client = SuspendingClient(onDownload = { throw workCancellation })
        useClient(client)

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        assertSame(workCancellation, unwrap(checkNotNull(actual.escaped)))
        // 已取消 Job 的挂起点交出的是「以工作 CE 为 cause 的副本」：不得再被追加回工作 CE 的 suppressed。
        assertTrue(
            "cycle through ${cycleIn(workCancellation)?.javaClass?.simpleName}",
            cycleIn(workCancellation) == null,
        )
        assertEquals(emptyList<Throwable>(), workCancellation.suppressed.toList())
    }

    // ------------------------------------------------- 失败动作的丢弃断开：lane 已被取消

    @Test
    fun `failed download disconnect releases the client when the lane is already cancelled`() = runTest {
        stubDownloadRun()
        lateinit var runner: Job
        val scopeCancellation = CancellationException("scope cancelling")
        val client = SuspendingClient(onDownload = {
            // 协程已被取消、底层调用才以普通异常收场：先取消运行本轮下载的协程（lane 随之取消），再抛普通异常。
            runner.cancel(scopeCancellation)
            throw SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
        })
        useClient(client)

        val actual = runOnSingleLane("f.mp4", "g.mp4") { runner = it }

        assertEquals(1, client.disconnectReleases.get())
        // 丢弃断开做完之后，已取消的 lane 在下一个挂起点由 CE 收场：整轮取消，下一文件不再派发。
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(scopeCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(failed = 1, notStarted = 1)), actual.counts)
        assertEquals(1, client.disconnectCalls.get())
        // 丢弃前所有权已解除：lane 退出时手里已经没有这个实例，不再关它一次。
        assertEquals(0, client.closeCalls.get())
    }

    // ------------------------------------------------- 重连前的断开：lane 已被取消

    @Test
    fun `connect retry disconnect releases the client when the lane is already cancelled`() = runTest {
        stubDownloadRun()
        lateinit var runner: Job
        val scopeCancellation = CancellationException("scope cancelling")
        val client = SuspendingClient(onConnect = {
            runner.cancel(scopeCancellation)
            throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.CONNECT)
        })
        useClient(client)

        val actual = runOnSingleLane("f.mp4") { runner = it }

        assertEquals(1, client.disconnectReleases.get())
        // 断开做完之后，已取消的 lane 在重试退避的挂起点由 CE 收场。
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(scopeCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(1, client.disconnectCalls.get())
        // 只建连过一次：取消之后没有再进入 connect。
        assertEquals(1, client.connectCalls.get())
        // 断开正常结束 ⇒「已解除」登记已撤回 ⇒ lane 退出仍然关闭它仍然持有的这一个。
        assertEquals(1, client.closeCalls.get())
        assertEquals(1, client.closeReleases.get())
    }

    // ------------------------------------------------- 下载重试前的重连断开（E5）：取消落在断开本身

    /**
     * 断开做完、所有权恢复之后，已取消的 lane 不再进入下一条 connect。
     * （基线原名：download retry reconnect releases the client when cancellation lands on its disconnect）
     */
    @Test
    fun `e5CancellationFinishesDisconnectBeforeSkippingImmediateReconnect`() = runTest {
        stubDownloadRun()
        lateinit var runner: Job
        val scopeCancellation = CancellationException("scope cancelling")
        val client = SuspendingClient(
            // 首次尝试以可重试的瞬态失败收场 ⇒ 下一次尝试开始前先断开重连（E5）。
            onDownload = {
                throw SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
            },
            // 断开已经开始、还没挂起时，取消才落到运行本轮下载的协程上（lane 随之取消）。
            onDisconnect = { runner.cancel(scopeCancellation) },
        )
        useClient(client)

        val actual = runOnSingleLane("f.mp4") { runner = it }

        assertEquals(1, client.disconnectReleases.get())
        // 断开照常做完，但所有权交接完成后的建连不再进入：只建连过一次、只下载过一次。
        assertEquals(1, client.connectCalls.get())
        assertEquals(1, client.downloadCalls.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(scopeCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(notStarted = 1)), actual.counts)
        assertEquals(1, client.disconnectCalls.get())
        // 断开做完 ⇒ 所有权恢复 ⇒ lane 退出时仍然关闭它手里这一个。
        assertEquals(1, client.closeCalls.get())
        assertEquals(1, client.closeReleases.get())
    }

    @Test
    fun `e5LaneCancellationNeverEntersFatalSecondConnect`() = runTest {
        stubDownloadRun()
        val laneCancellation = LaneCancellation()
        val lane = LaneIdentity()
        val connects = AtomicInteger()
        val client = SuspendingClient(
            // 首次尝试以可重试的瞬态失败收场 ⇒ 下一次尝试开始前先断开重连（E5）。
            onDownload = {
                throw SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
            },
            onConnect = {
                // 已取消的 lane 如果仍然走到第二次建连：底层以 Error 收场（不进白名单重试）。
                if (connects.incrementAndGet() > 1) throw LinkageError("second connect")
                lane.onConnect()
            },
            // 断开已经开始、还没挂起时只取消本 lane：运行本轮下载的协程保持活动。
            onDisconnect = { lane.cancel(laneCancellation) },
        )
        useClient(client)

        val actual = runOnSingleLane("f.mp4")

        // 第二次 connect 不再进入；断开与出口关闭照常做完。
        assertEquals(1, client.connectCalls.get())
        assertEquals(1, client.downloadCalls.get())
        assertEquals(1, client.disconnectCalls.get())
        assertEquals(1, client.disconnectReleases.get())
        assertEquals(1, client.closeCalls.get())
        assertEquals(1, client.closeReleases.get())
        // lane 以注入的取消收场，同一个对象可追到入口：整轮按取消收场，不计 UNKNOWN。
        assertSame(laneCancellation, lane.completionCause.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(laneCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(notStarted = 1)), actual.counts)
    }

    // ------------------------------------------------- 判活：逐文件动作正常返回之后、取下一项之前

    @Test
    fun `cancelledDiscardSkipsBufferedAction`() = runTest {
        val cancelled = AtomicBoolean(false)
        val nextPathsResolved = AtomicInteger()
        // 只数取消之后对下一项（g.mp4）的路径解析。
        stubDownloadRun(
            onPathResolved = { if (cancelled.get() && it == "g.mp4") nextPathsResolved.incrementAndGet() }
        )
        val creates = AtomicInteger()
        lateinit var runner: Job
        val scopeCancellation = CancellationException("scope cancelling")
        val client = SuspendingClient(
            // 首文件以终态业务失败收场 ⇒ 记账后丢弃断开；单 lane 的无界队列此时已缓存下一项。
            onDownload = {
                throw SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
            },
            // 丢弃断开已经开始、还没挂起时，取消运行本轮下载的协程（lane 随之取消）；断开照常做完。
            onDisconnect = {
                cancelled.set(true)
                runner.cancel(scopeCancellation)
            },
        )
        every { clientFactory.create(SyncProtocol.SMB) } answers {
            creates.incrementAndGet()
            client
        }

        val actual = runOnSingleLane("f.mp4", "g.mp4") { runner = it }

        // 下一项没有开始：取消之后没有再解析它的路径，也没有为它创建客户端。
        assertEquals(0, nextPathsResolved.get())
        assertEquals(1, creates.get())
        assertEquals(1, client.downloadCalls.get())
        // 首文件的失败丢弃断开照常做完；丢弃前所有权已解除，lane 退出不再关它。
        assertEquals(1, client.disconnectCalls.get())
        assertEquals(1, client.disconnectReleases.get())
        assertEquals(0, client.closeCalls.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(scopeCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(failed = 1, notStarted = 1)), actual.counts)
    }

    @Test
    fun `cancelledLastDiscardPropagatesLaneCancellation`() = runTest {
        stubDownloadRun()
        val laneCancellation = LaneCancellation()
        val lane = LaneIdentity()
        val client = SuspendingClient(
            // 队列里只有这一个文件，以终态业务失败收场 ⇒ 记账后丢弃断开。
            onDownload = {
                throw SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = "f.mp4")
            },
            onConnect = { lane.onConnect() },
            // 丢弃断开已经开始、还没挂起时只取消本 lane：运行本轮下载的协程保持活动。
            onDisconnect = { lane.cancel(laneCancellation) },
        )
        useClient(client)

        val actual = runOnSingleLane("f.mp4")

        // lane 的完成原因与入口逃出的 CE 都是注入的那一个：整轮按取消收场，已记账的那次失败保留。
        assertSame(laneCancellation, lane.completionCause.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(laneCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(failed = 1)), actual.counts)
        assertEquals(1, client.disconnectCalls.get())
        assertEquals(1, client.disconnectReleases.get())
        assertEquals(0, client.closeCalls.get())
    }

    @Test
    fun `lane cancelled after a committed download skips the buffered next action`() = runTest {
        val cancelled = AtomicBoolean(false)
        val nextPathsResolved = AtomicInteger()
        // 只数取消之后对下一项（g.mp4）的路径解析。
        stubDownloadRun(
            onPathResolved = { if (cancelled.get() && it == "g.mp4") nextPathsResolved.incrementAndGet() }
        )
        val laneCancellation = LaneCancellation()
        val lane = LaneIdentity()
        val client = SuspendingClient(onConnect = { lane.onConnect() })
        useClient(client)
        // 首文件提交成功之后，在它的成功审计里只取消本 lane；此时队列里已经缓存了下一项。
        coEvery {
            syncLogRepository.log(
                action = "DOWNLOAD", relativePath = "", status = "SUCCESS", dryRun = false,
                fileSize = any(), errorMessage = any()
            )
        } answers {
            cancelled.set(true)
            lane.cancel(laneCancellation)
        }

        val actual = runOnSingleLane("f.mp4", "g.mp4")

        // 已提交的那一个文件照常计入 done；下一项没有开始。
        assertEquals(0, nextPathsResolved.get())
        assertEquals(1, client.downloadCalls.get())
        assertEquals(listOf(RunCounts(done = 1, notStarted = 1)), actual.counts)
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertSame(laneCancellation, lane.completionCause.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(laneCancellation, unwrap(actual.escaped!!))
        // lane 仍然持有这个 client：退出时关闭一次，没有丢弃断开。
        assertEquals(1, client.closeCalls.get())
        assertEquals(1, client.closeReleases.get())
        assertEquals(0, client.disconnectCalls.get())
    }

    // ------------------------------------------------- 固化：取消落在 E5 之前的下载退避（所有权未交出）

    @Test
    fun `cancelBeforeE5BackoffKeepsOwnedClient`() = runTest {
        stubDownloadRun()
        val scopeCancellation = CancellationException("scope cancelling")
        val client = SuspendingClient(
            // 首次尝试以可重试的瞬态失败收场 ⇒ 停进下载退避；E5 的断开重连在退避之后。
            onDownload = {
                throw SyncException(SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD, path = "f.mp4")
            },
        )
        useClient(client)

        val actual = runOnSingleLane(
            "f.mp4",
            awaitRunner = { runner ->
                // 让 lane 停进退避（虚拟时间不前进），此时取消：所有权还在 lane 手里。
                testScheduler.runCurrent()
                runner.cancel(scopeCancellation)
                runner.join()
            },
        )

        assertEquals(1, client.connectCalls.get())
        assertEquals(1, client.downloadCalls.get())
        // 退避期间没有走到 E5：没有重连断开，lane 退出关闭它仍然持有的这一个。
        assertEquals(0, client.disconnectCalls.get())
        assertEquals(1, client.closeCalls.get())
        assertEquals(1, client.closeReleases.get())
        assertTrue("escaped=${actual.escaped}", actual.escaped is CancellationException)
        assertSame(scopeCancellation, unwrap(actual.escaped!!))
        assertEquals(SyncPhase.CANCELLED, actual.progress)
        assertEquals(listOf(RunCounts(notStarted = 1)), actual.counts)
    }
}

package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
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
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 针对 DELETE_BOTH 并发删除复审缺陷（P1-3 审计取消冲刷、P1-4 兄弟 lane 收尾隔离与 reviewCode 优先级、
 * P1-5 本地阶段取消清理活跃项）的确定性回归测试。
 */
class SyncDeleteLaneReviewRegressionTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val storagePaths = mockk<StoragePaths>()
    private val context = mockk<Context>(relaxed = true)
    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
    private val clockMs = AtomicLong(1_000L)
    private val publisher = SyncProgressPublisher(currentTimeMs = { clockMs.addAndGet(1_000L) })
    private val authorizations = DeleteAuthorizations()

    private val relation = SyncRelation(
        id = 1L,
        name = "rel",
        syncSourceId = 10L,
        remotePath = "/remote",
        localBasePath = "videos",
    )
    private val source = SyncSource(
        id = 10L,
        name = "src",
        protocol = SyncProtocol.SFTP,
        host = "h",
        port = 22,
        username = "u",
        password = "p",
    )
    private val endpoint = DeleteEndpoint.from(source, "rev-1", relation)

    @Before
    fun setUp() {
        DebugLogger.clear()
    }

    private class ScriptedClient(
        val id: Int,
        private val onConnect: suspend (ScriptedClient) -> Unit = {},
        private val onDisconnect: suspend (ScriptedClient) -> Unit = {},
        private val onDelete: suspend (ScriptedClient, String) -> Unit = { _, _ -> },
    ) : RemoteFileClient, QuarantinedRemoteDelete {
        val disconnectCount = AtomicInteger(0)

        override suspend fun connect(source: SyncSource, remotePath: String) {
            onConnect(this)
        }

        override suspend fun testConnection(source: SyncSource, remotePath: String): Boolean = true

        override suspend fun listFiles(path: String): List<RemoteFile> = emptyList()
        override suspend fun listDirectories(path: String): List<RemoteFile> = emptyList()
        override suspend fun downloadTo(
            remotePath: String,
            sink: OutputStream,
            onProgress: ((Long, Long) -> Unit)?,
        ): Boolean = true

        override suspend fun deleteFile(remotePath: String): Boolean = true

        override suspend fun disconnect() {
            disconnectCount.incrementAndGet()
            onDisconnect(this)
        }

        override suspend fun close() {
            disconnect()
        }

        override suspend fun verifyDeleteQuarantineClean() = Unit

        override suspend fun ensureDeleteQuarantineLanes(runId: String, laneIndices: List<Int>) = Unit

        override suspend fun verifyDeleteQuarantineLaneEmpty(runId: String, laneIndex: Int) = Unit

        override suspend fun quarantineAndDelete(
            path: String,
            expected: RemoteDownloadVersion,
            scanId: String,
            quarantineLaneDir: String?,
            stillAuthorized: suspend () -> Boolean,
        ) {
            onDelete(this, path)
        }
    }

    private fun prepareActions(count: Int): List<SyncAction> {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "rev-1")
        every { storagePaths.toPathUnderBase(any(), any()) } answers { "videos/${secondArg<String>()}" }
        coEvery { store.delete(any<Long>()) } returns true
        coEvery { store.deleteThumb(any<Long>()) } returns true
        coEvery { store.checkExistence(any<Long>()) } returns MediaExistence.EXISTS
        coEvery { store.checkThumbExistence(any<Long>()) } returns MediaExistence.EXISTS
        return (1..count).map { idx ->
            val rel = "f$idx.mp4"
            val rowId = 100L + idx
            val mtime = 1_000L + idx
            val row = VideoItemEntity(
                id = rowId,
                syncRelationId = 1L,
                relativePath = rel,
                fileName = rel,
                fileSize = 10L * idx,
                remoteModifiedTime = mtime,
            )
            val action = SyncAction(SyncActionType.DELETE_BOTH, rel, row.fileSize, mtime)
            coEvery { videoRepository.getById(rowId) } returns row
            coEvery { videoRepository.getByRelativePathAndRelationId(rel, 1L) } returns row
            coEvery { playbackRepository.getByVideoId(rowId) } returns PlaybackRecordEntity(
                videoItemId = rowId,
                isTrashed = true,
            )
            authorizations.add(action, DeleteAuthorization(endpoint, row, "videos/$rel", "scan-$idx"))
            action
        }
    }

    private fun createExecutor(
        clients: MutableList<ScriptedClient>,
        onConnect: suspend (ScriptedClient) -> Unit = {},
        onDisconnect: suspend (ScriptedClient) -> Unit = {},
        onDelete: suspend (ScriptedClient, String) -> Unit = { _, _ -> },
    ): SyncDeleteExecutor {
        val nextId = AtomicInteger(0)
        val factory = mockk<RemoteFileClientFactory>()
        every { factory.create(SyncProtocol.SFTP) } answers {
            ScriptedClient(nextId.getAndIncrement(), onConnect, onDisconnect, onDelete).also(clients::add)
        }
        return SyncDeleteExecutor(
            syncRelationRepository = syncRelationRepository,
            syncSourceRepository = syncSourceRepository,
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            syncLogRepository = syncLogRepository,
            remoteFileClientFactory = factory,
            storagePaths = storagePaths,
            context = context,
            progressPublisher = publisher,
            storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
            deleteAuthorizations = authorizations,
            ioDispatcher = Dispatchers.IO,
        )
    }

    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    @Test
    fun `cancellation after first action succeeds still flushes buffered audit record`() = runBlocking {
        val actions = prepareActions(2)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val secondEntered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val batches = Collections.synchronizedList(mutableListOf<List<SyncLogEntity>>())
        coEvery { syncLogRepository.logAll(any()) } coAnswers {
            batches.add(firstArg<List<SyncLogEntity>>().toList())
        }

        val sut = createExecutor(clients, onDelete = { _, path ->
            if (path == "videos/f2.mp4") {
                secondEntered.complete(Unit)
                never.await()
            }
        })

        var caught: Throwable? = null
        val runJob = launch {
            caught = runCatching { sut.executeDeleteRunLocked(1L, actions) }.exceptionOrNull()
        }
        withTimeout(5_000L) {
            publisher.progress.first { it.completedFiles >= 1 }
            secondEntered.await()
        }
        runJob.cancel(CancellationException("user cancel"))
        withTimeout(5_000L) { runJob.join() }

        assertTrue(caught is CancellationException)
        val flushed = batches.flatten()
        assertEquals(1, flushed.size)
        assertEquals("DELETE_BOTH", flushed.single().action)
        assertEquals("SUCCESS", flushed.single().status)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertTrue(publisher.value.activeDeletes.isEmpty())
    }

    @Test
    fun `cancellation during full batch audit logAll completes batch write and propagates CE`() = runBlocking {
        val actions = prepareActions(DELETE_AUDIT_LOG_FLUSH_THRESHOLD + 1)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val batchEntered = CompletableDeferred<Unit>()
        val releaseBatch = CompletableDeferred<Unit>()
        val persistedBatches = Collections.synchronizedList(mutableListOf<List<SyncLogEntity>>())
        coEvery { syncLogRepository.logAll(any()) } coAnswers {
            val batch = firstArg<List<SyncLogEntity>>().toList()
            if (batch.size == DELETE_AUDIT_LOG_FLUSH_THRESHOLD && batchEntered.complete(Unit)) {
                releaseBatch.await()
                // 若未包在 NonCancellable 中，此处会在取消后抛 CE 导致持久化缺失
                yield()
            }
            persistedBatches.add(batch)
        }

        val sut = createExecutor(clients)
        val userCancel = CancellationException("cancel mid batch flush")
        var caught: Throwable? = null
        val runJob = launch {
            caught = runCatching { sut.executeDeleteRunLocked(1L, actions) }.exceptionOrNull()
        }
        withTimeout(5_000L) { batchEntered.await() }
        runJob.cancel(userCancel)
        releaseBatch.complete(Unit)
        withTimeout(5_000L) { runJob.join() }

        assertSame(userCancel, unwrap(checkNotNull(caught)))
        assertTrue(
            persistedBatches.any { batch ->
                batch.size == DELETE_AUDIT_LOG_FLUSH_THRESHOLD && batch.all { it.status == "SUCCESS" }
            },
        )
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertTrue(publisher.value.activeDeletes.isEmpty())
    }

    @Test
    fun `sibling lane disconnect throwing CancellationException lets other lanes finish`() = runBlocking {
        val actions = prepareActions(3)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val pausedCount = AtomicInteger(0)
        val twoOthersPaused = CompletableDeferred<Unit>()
        val siblingDisconnected = CompletableDeferred<Unit>()

        val sut = createExecutor(
            clients,
            onDisconnect = { client ->
                if (client.id == 1) {
                    siblingDisconnected.complete(Unit)
                    throw CancellationException("sibling disconnect cancel")
                }
            },
            onDelete = { client, _ ->
                if (client.id == 1) {
                    twoOthersPaused.await()
                } else {
                    currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = true
                    if (pausedCount.incrementAndGet() == 2) twoOthersPaused.complete(Unit)
                    siblingDisconnected.await()
                }
            },
        )

        val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 3, failed = 0, uncertain = 0, notStarted = 0), result.counts)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertEquals(3, publisher.value.completedFiles)
        assertTrue(publisher.value.activeDeletes.isEmpty())
        assertTrue(clients.all { it.disconnectCount.get() == 1 })
        assertTrue(
            DebugLogger.snapshot().any {
                it.level == DebugLogger.Level.WARN && it.message.startsWith("DELETE_BOTH lane close")
            },
        )
    }

    @Test
    fun `recordReviewCode follows REMOTE_DELETE_FAILED over SCAN_QUARANTINE_BLOCKED over others`() {
        val state1 = DeleteRunState(3)
        state1.recordReviewCode(SyncErrorCode.AUTHENTICATION_FAILED)
        state1.recordReviewCode(SyncErrorCode.HOST_KEY_MISMATCH)
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, state1.reviewCode.get())
        state1.recordReviewCode(SyncErrorCode.SCAN_QUARANTINE_BLOCKED)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, state1.reviewCode.get())
        state1.recordReviewCode(SyncErrorCode.REMOTE_DELETE_FAILED)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, state1.reviewCode.get())
        state1.recordReviewCode(SyncErrorCode.SCAN_QUARANTINE_BLOCKED)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, state1.reviewCode.get())
    }

    @Test
    fun `uncertain failure overrides earlier AUTHENTICATION_FAILED reviewCode`() = runBlocking {
        val actions = prepareActions(2)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val uncertainEntered = CompletableDeferred<Unit>()

        val sut = createExecutor(clients, onDelete = { _, path ->
            if (path == "videos/f1.mp4") {
                uncertainEntered.await()
                currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = false
                throw SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DELETE)
            } else {
                currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = true
                uncertainEntered.complete(Unit)
                publisher.progress.first { frame ->
                    frame.failures.any { it.code == SyncErrorCode.AUTHENTICATION_FAILED }
                }
                throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
            }
        })

        val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, result.counts.code)
        assertEquals(1, result.counts.failed)
        assertEquals(1, result.counts.uncertain)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
    }

    private fun assertUncertainRemoteDeletePreserved(
        result: BothEndsDeleteResult,
        expectedOutcome: SyncRunOutcome,
        expectedPhase: SyncPhase,
        persisted: SyncOutcome,
        keptId: Long,
    ) {
        val expectedCounts = RunCounts(
            done = 1, failed = 0, uncertain = 1, notStarted = 0, code = SyncErrorCode.REMOTE_DELETE_FAILED,
        )
        assertEquals(expectedOutcome, result.outcome)
        assertEquals(expectedCounts, result.counts)
        assertEquals(expectedPhase, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(1, publisher.value.completedFiles)
        assertEquals(0, publisher.value.failedFiles)
        assertEquals(1, publisher.value.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
        assertTrue(publisher.value.activeDeletes.isEmpty())
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED.name, persisted.errorCode)
        assertTrue(keptId == 101L || keptId == 102L)
        coVerify(exactly = 0) { store.delete(keptId) }
        coVerify(exactly = 0) { store.deleteThumb(keptId) }
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(keptId) }
    }

    @Test
    fun `post-rename failure combined with sibling disconnect Error preserves REMOTE_DELETE_FAILED review code`() =
        runBlocking {
            val actions = prepareActions(2)
            val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
            val outcomes = mutableListOf<SyncOutcome>()
            coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { outcomes.add(secondArg()) }
            val started = AtomicInteger(0)
            val bothStarted = CompletableDeferred<Unit>()
            val failedRowId = AtomicLong(0L)

            val sut = createExecutor(
                clients,
                onDisconnect = { client ->
                    if (client.id == 1) throw AssertionError("sibling disconnect fatal")
                },
                onDelete = { client, path ->
                    if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                    bothStarted.await()
                    if (client.id == 0) {
                        failedRowId.set(if (path == "videos/f1.mp4") 101L else 102L)
                        currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = true
                        throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
                    } else {
                        publisher.progress.first { it.uncertainFiles == 1 }
                    }
                },
            )

            val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

            val persisted = outcomes.single()
            assertEquals(SyncOutcome.Status.FAILED, persisted.status)
            assertUncertainRemoteDeletePreserved(
                result, SyncRunOutcome.FAILED, SyncPhase.FAILED, persisted, failedRowId.get(),
            )
            assertTrue(
                DebugLogger.snapshot().any {
                    it.level == DebugLogger.Level.ERROR &&
                        it.message.startsWith("DELETE_BOTH failed:") &&
                        it.message.contains("AssertionError")
                },
            )
        }

    @Test
    fun `post-rename review code survives outer lane0 disconnect Error with local copy preserved`() =
        runBlocking {
            val actions = prepareActions(2)
            val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
            val outcomes = mutableListOf<SyncOutcome>()
            coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { outcomes.add(secondArg()) }
            val started = AtomicInteger(0)
            val bothStarted = CompletableDeferred<Unit>()
            val failedRowId = AtomicLong(0L)

            val sut = createExecutor(
                clients,
                onDisconnect = { client ->
                    if (client.id == 0) throw AssertionError("lane0 outer disconnect fatal")
                },
                onDelete = { client, path ->
                    if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                    bothStarted.await()
                    if (client.id == 0) {
                        failedRowId.set(if (path == "videos/f1.mp4") 101L else 102L)
                        currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = true
                        throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
                    } else {
                        publisher.progress.first { it.uncertainFiles == 1 }
                    }
                },
            )

            val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

            val persisted = outcomes.single()
            assertEquals(SyncOutcome.Status.PARTIAL_FAILED, persisted.status)
            assertUncertainRemoteDeletePreserved(
                result, SyncRunOutcome.PARTIAL_FAILED, SyncPhase.PARTIAL_FAILED, persisted, failedRowId.get(),
            )
            assertTrue(
                DebugLogger.snapshot().any {
                    it.level == DebugLogger.Level.ERROR &&
                        it.message.startsWith("DELETE_BOTH disconnect failed:") &&
                        it.message.contains("AssertionError") &&
                        !it.message.contains("lane0 outer disconnect fatal")
                },
            )
        }

    @Test
    fun `sibling connect AUTHENTICATION_FAILED in prepare stage fails run with zero deletes`() = runBlocking {
        val actions = prepareActions(2)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val deleteCalls = AtomicInteger(0)

        val sut = createExecutor(
            clients,
            onConnect = { client ->
                if (client.id == 1) {
                    throw SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.DELETE)
                }
            },
            onDelete = { _, _ ->
                deleteCalls.incrementAndGet()
            },
        )

        val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

        assertEquals(0, deleteCalls.get())
        assertEquals(SyncRunOutcome.FAILED, result.outcome)
        assertEquals(RunCounts(notStarted = 2, code = SyncErrorCode.AUTHENTICATION_FAILED), result.counts)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(0, publisher.value.completedFiles)
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, publisher.value.remoteDeleteReviewCode)
        assertTrue(clients.all { it.disconnectCount.get() == 1 })
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(
                1L,
                SyncOutcome(SyncOutcome.Status.FAILED, errorCode = SyncErrorCode.AUTHENTICATION_FAILED.name),
            )
        }
    }

    @Test
    fun `cancellation during local phase clears activeDeletes`() = runBlocking {
        val actions = prepareActions(1)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val localEntered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        coEvery { store.delete(any<Long>()) } coAnswers {
            localEntered.complete(Unit)
            never.await()
            true
        }

        val sut = createExecutor(clients)
        var caught: Throwable? = null
        val runJob = launch {
            caught = runCatching { sut.executeDeleteRunLocked(1L, actions) }.exceptionOrNull()
        }
        withTimeout(5_000L) { localEntered.await() }
        runJob.cancel(CancellationException("cancel local phase"))
        withTimeout(5_000L) { runJob.join() }

        assertTrue(caught is CancellationException)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertTrue(publisher.value.activeDeletes.isEmpty())
    }

    @Test
    fun `Error after rename counts item as uncertain with REMOTE_DELETE_FAILED and not notStarted`() = runBlocking {
        val actions = prepareActions(2)
        val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
        val batches = Collections.synchronizedList(mutableListOf<List<SyncLogEntity>>())
        val siblingEntered = CompletableDeferred<Unit>()
        coEvery { syncLogRepository.logAll(any()) } coAnswers {
            batches.add(firstArg<List<SyncLogEntity>>().toList())
        }

        val sut = createExecutor(clients, onDelete = { _, path ->
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            if (path == "videos/f1.mp4") {
                attempt.renameMayHaveRun = true
                // Wait until the sibling lane declared "no rename yet" so the fatal error
                // cannot race the default fail-closed flag into an extra uncertain count.
                withTimeout(5_000L) { siblingEntered.await() }
                throw OutOfMemoryError("fatal-after-rename")
            }
            // Pre-rename item held on sibling lane: must not be counted as uncertain when halted.
            attempt.renameMayHaveRun = false
            siblingEntered.complete(Unit)
            delay(2_000L)
        })

        val result = withTimeout(5_000L) { sut.executeDeleteRunLocked(1L, actions, runId = "run-error-after-rename") }

        assertEquals(SyncRunOutcome.FAILED, result.outcome)
        assertEquals(
            RunCounts(done = 0, failed = 0, uncertain = 1, notStarted = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED),
            result.counts,
        )
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals("run-error-after-rename", publisher.value.deleteRunId)
        assertEquals(1, publisher.value.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
        val logged = batches.flatten()
        assertEquals(1, logged.size)
        assertEquals("DELETE_BOTH", logged.single().action)
        assertEquals("FAILED", logged.single().status)
        assertEquals(10L, logged.single().fileSize)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(
                1L,
                SyncOutcome(SyncOutcome.Status.FAILED, errorCode = SyncErrorCode.REMOTE_DELETE_FAILED.name),
            )
        }
    }

    @Test
    fun `PARTIAL_FAILED followed by disconnect CancellationException retains runId review code and counts`() =
        runBlocking {
            val actions = prepareActions(2)
            val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
            val sut = createExecutor(
                clients,
                onDelete = { _, path ->
                    if (path == "videos/f2.mp4") {
                        val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
                        attempt.renameMayHaveRun = true
                        throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
                    }
                },
                onDisconnect = { client ->
                    if (client.id == 0) throw CancellationException("disconnect cancelled")
                },
            )

            val thrown = runCatching {
                withTimeout(5_000L) { sut.executeDeleteRunLocked(1L, actions, runId = "run-partial-disconnect-ce") }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            assertEquals("run-partial-disconnect-ce", publisher.value.deleteRunId)
            assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
            assertFalse(publisher.value.isRunning)
            assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
            assertEquals(1, publisher.value.uncertainFiles)
            assertEquals(2, publisher.value.totalFiles)
        }

    @Test
    fun `cancellation after rename followed by disconnect Error retains runId and review code on CANCELLED frame`() =
        runBlocking {
            val actions = prepareActions(2)
            val clients = Collections.synchronizedList(mutableListOf<ScriptedClient>())
            val renamed = CompletableDeferred<Unit>()
            val never = CompletableDeferred<Unit>()
            val siblingEntered = CompletableDeferred<Unit>()
            val disconnectError = AssertionError("disconnect fatal after cancel")
            val sut = createExecutor(
                clients,
                onDelete = { _, path ->
                    val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
                    if (path == "videos/f1.mp4") {
                        attempt.renameMayHaveRun = true
                        renamed.complete(Unit)
                        never.await()
                    } else {
                        // Declare pre-rename before the sibling observes it, so cancellation
                        // accounting is deterministic instead of racing the default fail-closed flag.
                        attempt.renameMayHaveRun = false
                        siblingEntered.complete(Unit)
                        never.await()
                    }
                },
                onDisconnect = { client ->
                    if (client.id == 0) throw disconnectError
                },
            )

            var caught: Throwable? = null
            val runJob = launch {
                caught = runCatching {
                    sut.executeDeleteRunLocked(1L, actions, runId = "run-cancel-disconnect-error")
                }.exceptionOrNull()
            }
            withTimeout(5_000L) { renamed.await() }
            withTimeout(5_000L) { siblingEntered.await() }
            runJob.cancel(CancellationException("user cancelled"))
            withTimeout(5_000L) { runJob.join() }

            assertSame(disconnectError, caught?.let(::unwrap))
            assertTrue(disconnectError.suppressedExceptions.any { it is CancellationException })
            assertEquals("run-cancel-disconnect-error", publisher.value.deleteRunId)
            assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
            assertFalse(publisher.value.isRunning)
            assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
            assertEquals(1, publisher.value.uncertainFiles)
        }
}

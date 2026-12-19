package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncFailureItem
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SyncDeleteExecutorConcurrencyTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val storagePaths = mockk<StoragePaths>()
    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
    private val context = mockk<Context>(relaxed = true)
    private val clockMs = AtomicLong(1_000L)
    private val publisher = SyncProgressPublisher(currentTimeMs = { clockMs.addAndGet(1_000L) })
    private val authorizations = DeleteAuthorizations()

    private val relation = SyncRelation(
        id = 1L,
        name = "r",
        syncSourceId = 10L,
        remotePath = "/remote",
        localBasePath = "videos",
    )
    private val source = SyncSource(
        id = 10L,
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "h",
        port = 22,
        username = "u",
        password = "p",
    )
    private val endpoint = DeleteEndpoint.from(source, "rev-1", relation)

    private class FakeQuarantineClient(
        val id: Int,
        private val onPrepare: suspend (FakeQuarantineClient) -> Unit = {},
        private val onDelete: suspend (FakeQuarantineClient, String) -> Unit = { _, _ -> },
        private val onDisconnect: suspend (FakeQuarantineClient) -> Unit = {},
    ) : RemoteFileClient, QuarantinedRemoteDelete {
        val connectCount = AtomicInteger(0)
        val disconnectCount = AtomicInteger(0)
        val prepareCount = AtomicInteger(0)
        val deleteCount = AtomicInteger(0)
        val sessionPrepared = AtomicBoolean(false)
        @Volatile
        var connectedRemotePath: String? = null

        override suspend fun connect(source: SyncSource, remotePath: String) {
            connectCount.incrementAndGet()
            connectedRemotePath = remotePath
            sessionPrepared.set(false)
        }

        override suspend fun testConnection(source: SyncSource, remotePath: String): Boolean = true

        override suspend fun listFiles(path: String): List<RemoteFile> = emptyList()

        override suspend fun listDirectories(path: String): List<RemoteFile> = emptyList()

        override suspend fun downloadTo(
            remotePath: String,
            sink: OutputStream,
            onProgress: ((Long, Long) -> Unit)?,
        ): Boolean = false

        override suspend fun deleteFile(remotePath: String): Boolean = true

        override suspend fun disconnect() {
            disconnectCount.incrementAndGet()
            sessionPrepared.set(false)
            onDisconnect(this)
        }

        override suspend fun close() {
            disconnect()
        }

        override suspend fun verifyDeleteQuarantineClean() {
            prepareCount.incrementAndGet()
            sessionPrepared.set(false)
            onPrepare(this)
            sessionPrepared.set(true)
        }

        override suspend fun ensureDeleteQuarantineLanes(runId: String, laneIndices: List<Int>) = Unit

        override suspend fun verifyDeleteQuarantineLaneEmpty(runId: String, laneIndex: Int) = Unit

        override suspend fun quarantineAndDelete(
            path: String,
            expected: RemoteDownloadVersion,
            scanId: String,
            quarantineLaneDir: String?,
            stillAuthorized: suspend () -> Boolean,
        ) {
            deleteCount.incrementAndGet()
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
            val row = VideoItemEntity(
                id = rowId,
                syncRelationId = 1L,
                relativePath = rel,
                fileName = rel,
                fileSize = 10L * idx,
                remoteModifiedTime = 1_000L,
                dateSynced = 1L,
            )
            val action = SyncAction(SyncActionType.DELETE_BOTH, rel, row.fileSize, row.remoteModifiedTime ?: 0L)
            coEvery { videoRepository.getById(rowId) } returns row
            coEvery { videoRepository.getByRelativePathAndRelationId(rel, 1L) } returns row
            coEvery { playbackRepository.getByVideoId(rowId) } returns
                PlaybackRecordEntity(videoItemId = rowId, isTrashed = true)
            authorizations.add(action, DeleteAuthorization(endpoint, row, "videos/$rel", "scan"))
            action
        }
    }

    private fun createExecutor(
        clients: MutableList<FakeQuarantineClient>,
        onPrepare: suspend (FakeQuarantineClient) -> Unit = {},
        onDelete: suspend (FakeQuarantineClient, String) -> Unit = { _, _ -> },
        onDisconnect: suspend (FakeQuarantineClient) -> Unit = {},
    ): SyncDeleteExecutor {
        val nextId = AtomicInteger(0)
        val factory = mockk<RemoteFileClientFactory>()
        every { factory.create(SyncProtocol.SFTP) } answers {
            FakeQuarantineClient(nextId.getAndIncrement(), onPrepare, onDelete, onDisconnect)
                .also { client -> clients.add(client) }
        }
        return SyncDeleteExecutor(
            syncRelationRepository,
            syncSourceRepository,
            videoRepository,
            playbackRepository,
            syncLogRepository,
            factory,
            storagePaths,
            context,
            publisher,
            storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
            deleteAuthorizations = authorizations,
            ioDispatcher = Dispatchers.IO,
        )
    }

    private fun captureAuditBatches(): MutableList<List<SyncLogEntity>> {
        val batches = Collections.synchronizedList(mutableListOf<List<SyncLogEntity>>())
        coEvery { syncLogRepository.logAll(any()) } coAnswers {
            batches.add(firstArg<List<SyncLogEntity>>().toList())
        }
        return batches
    }

    @Test
    fun `Stage A verifyDeleteQuarantineClean runs once per connected lane`() = runBlocking {
        val actions = prepareActions(5)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val preparedAtDelete = Collections.synchronizedList(mutableListOf<Boolean>())
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val threeActive = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<Unit>()
        val batches = captureAuditBatches()

        val sut = createExecutor(clients, onDelete = { client, _ ->
            preparedAtDelete.add(client.sessionPrepared.get())
            val now = inFlight.incrementAndGet()
            peakInFlight.accumulateAndGet(now, ::maxOf)
            if (now >= DELETE_MAX_CONCURRENCY) threeActive.complete(Unit)
            releaseAll.await()
            inFlight.decrementAndGet()
        })

        val job = async { sut.executeDeleteRunLocked(1L, actions) }
        withTimeout(5_000L) { threeActive.await() }
        releaseAll.complete(Unit)
        val result = withTimeout(5_000L) { job.await() }

        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 5, failed = 0, uncertain = 0, notStarted = 0), result.counts)
        assertEquals(DELETE_MAX_CONCURRENCY, peakInFlight.get())
        assertEquals(DELETE_MAX_CONCURRENCY, clients.size)
        assertEquals(DELETE_MAX_CONCURRENCY, clients.sumOf { it.prepareCount.get() })
        assertTrue(clients.all { it.prepareCount.get() == 1 })
        assertTrue(preparedAtDelete.size == 5 && preparedAtDelete.all { it })
        assertTrue(clients.all { it.disconnectCount.get() == 1 })
        assertEquals(1, batches.size)
        assertEquals(5, batches.single().size)
        assertTrue(batches.single().all { it.action == "DELETE_BOTH" && it.status == "SUCCESS" })
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertEquals(5, publisher.value.stageCompletedFiles)
        assertEquals(5, publisher.value.stageTotalFiles)
        assertTrue(publisher.value.activeDeletes.isEmpty())
        assertTrue(publisher.value.failures.isEmpty())
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.SUCCESS)) }
        coVerify(exactly = 1) { syncLogRepository.clearOldLogs() }
    }

    @Test
    fun `sibling lane prepare SCAN_QUARANTINE_BLOCKED fails stage with zero deletes`() =
        runBlocking {
            val actions = prepareActions(4)
            val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
            val sut = createExecutor(
                clients,
                onPrepare = { client ->
                    if (client.id != 0) {
                        throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
                    }
                },
            )

            val result = withTimeout(5_000L) { async { sut.executeDeleteRunLocked(1L, actions) }.await() }

            val lane0 = clients.first { it.id == 0 }
            val siblings = clients.filter { it.id != 0 }
            assertTrue(siblings.isNotEmpty())
            assertTrue(clients.all { it.deleteCount.get() == 0 })
            assertTrue(
                siblings.any { it.prepareCount.get() == 1 && it.connectedRemotePath == lane0.connectedRemotePath },
            )
            assertTrue(siblings.all { !it.sessionPrepared.get() })
            assertEquals(SyncRunOutcome.FAILED, result.outcome)
            assertEquals(
                RunCounts(
                    done = 0,
                    failed = 0,
                    uncertain = 0,
                    notStarted = 4,
                    code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
                ),
                result.counts,
            )
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, publisher.value.remoteDeleteReviewCode)
            assertTrue(clients.all { it.disconnectCount.get() == 1 })
            coVerify(exactly = 1) {
                syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any())
            }
        }

    @Test
    fun `healthy batch with delayed sibling prepare finishes all actions without false quarantine block`() =
        runBlocking {
            val actions = prepareActions(5)
            val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
            val quarantineEntries = ConcurrentHashMap.newKeySet<String>()
            val lane0Prepared = CompletableDeferred<Unit>()
            val allowSlowSiblingPrepare = CompletableDeferred<Unit>()
            val preparedCount = AtomicInteger(0)
            val sawUnpreparedAtDelete = AtomicBoolean(false)

            val sut = createExecutor(
                clients,
                onPrepare = { client ->
                    if (client.id == 0) {
                        if (quarantineEntries.isNotEmpty()) {
                            throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
                        }
                        preparedCount.incrementAndGet()
                        lane0Prepared.complete(Unit)
                    } else {
                        if (client.id == 1) {
                            lane0Prepared.await()
                            allowSlowSiblingPrepare.await()
                        }
                        if (quarantineEntries.isNotEmpty()) {
                            throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
                        }
                        preparedCount.incrementAndGet()
                    }
                },
                onDelete = { _, path ->
                    if (preparedCount.get() < DELETE_MAX_CONCURRENCY) {
                        sawUnpreparedAtDelete.set(true)
                    }
                    // 模拟 rename→rm 窗口内隔离区短暂非空：阶段 A 已结束，兄弟校验不会撞上在途文件。
                    quarantineEntries.add(path)
                    try {
                        kotlinx.coroutines.yield()
                    } finally {
                        quarantineEntries.remove(path)
                    }
                },
            )

            val job = async { sut.executeDeleteRunLocked(1L, actions) }
            withTimeout(5_000L) { lane0Prepared.await() }
            // 在慢兄弟完成准备前，lane 0 不得开始任何删除动作。
            assertTrue(synchronized(clients) { clients.toList() }.all { it.deleteCount.get() == 0 })
            assertTrue(quarantineEntries.isEmpty())
            allowSlowSiblingPrepare.complete(Unit)
            val result = withTimeout(5_000L) { job.await() }

            assertFalse(sawUnpreparedAtDelete.get())
            assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
            assertEquals(RunCounts(done = 5, failed = 0, uncertain = 0, notStarted = 0), result.counts)
            assertNull(result.counts.code)
            assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
            assertNull(publisher.value.remoteDeleteReviewCode)
            assertTrue(quarantineEntries.isEmpty())
            assertTrue(clients.all { it.disconnectCount.get() == 1 })
        }

    @Test
    fun `session prepare SCAN_QUARANTINE_BLOCKED stops before dispatching actions`() = runBlocking {
        val actions = prepareActions(4)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val sut = createExecutor(clients, onPrepare = {
            throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
        })

        val result = sut.executeDeleteRunLocked(1L, actions)

        assertEquals(SyncRunOutcome.FAILED, result.outcome)
        assertEquals(
            RunCounts(notStarted = 4, code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
            result.counts,
        )
        assertTrue(clients.isNotEmpty() && clients.size <= DELETE_MAX_CONCURRENCY)
        assertTrue(clients.all { it.deleteCount.get() == 0 })
        assertTrue(clients.all { it.disconnectCount.get() == 1 })
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, publisher.value.remoteDeleteReviewCode)
        coVerify(exactly = 1) {
            syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any())
        }
    }

    @Test
    fun `uncertain failure halts dispatch without cancelling sibling lanes past rename`() = runBlocking {
        val actions = prepareActions(6)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val startedPaths = ConcurrentHashMap.newKeySet<String>()
        val threeEntered = CompletableDeferred<Unit>()
        val releaseSiblings = CompletableDeferred<Unit>()
        val siblingCancelled = AtomicInteger(0)

        val sut = createExecutor(clients, onDelete = { _, path ->
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            attempt.renameMayHaveRun = true
            startedPaths.add(path)
            if (startedPaths.size >= DELETE_MAX_CONCURRENCY) threeEntered.complete(Unit)
            threeEntered.await()
            if (path == "videos/f1.mp4") {
                throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
            }
            try {
                releaseSiblings.await()
            } catch (e: CancellationException) {
                siblingCancelled.incrementAndGet()
                throw e
            }
        })

        val job = async { sut.executeDeleteRunLocked(1L, actions) }
        withTimeout(5_000L) { publisher.progress.first { it.uncertainFiles == 1 } }
        releaseSiblings.complete(Unit)
        val result = withTimeout(5_000L) { job.await() }

        assertEquals(0, siblingCancelled.get())
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(
            RunCounts(done = 2, failed = 0, uncertain = 1, notStarted = 3, code = SyncErrorCode.REMOTE_DELETE_FAILED),
            result.counts,
        )
        assertEquals(3, clients.sumOf { it.deleteCount.get() })
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
        assertEquals(
            listOf(SyncFailureItem("f1.mp4", SyncErrorCode.REMOTE_DELETE_FAILED, SyncActionType.DELETE_BOTH)),
            publisher.value.failures,
        )
        assertTrue(publisher.value.activeDeletes.isEmpty())
    }

    @Test
    fun `SCAN_QUARANTINE_BLOCKED in lane halts dispatch without cancelling in-flight siblings`() = runBlocking {
        val actions = prepareActions(6)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { outcomes.add(secondArg()) }
        val started = AtomicInteger(0)
        val threeEntered = CompletableDeferred<Unit>()
        val releaseSiblings = CompletableDeferred<Unit>()
        val siblingCancelled = AtomicInteger(0)

        val sut = createExecutor(clients, onDelete = { _, path ->
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            val count = started.incrementAndGet()
            if (count >= DELETE_MAX_CONCURRENCY) threeEntered.complete(Unit)
            threeEntered.await()
            if (path == "videos/f1.mp4") {
                attempt.renameMayHaveRun = false
                throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
            }
            attempt.renameMayHaveRun = true
            try {
                releaseSiblings.await()
            } catch (e: CancellationException) {
                siblingCancelled.incrementAndGet()
                throw e
            }
        })

        val job = async { sut.executeDeleteRunLocked(1L, actions) }
        withTimeout(5_000L) { publisher.progress.first { it.failedFiles == 1 } }
        releaseSiblings.complete(Unit)
        val result = withTimeout(5_000L) { job.await() }

        assertEquals(0, siblingCancelled.get())
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(
            RunCounts(
                done = 2,
                failed = 1,
                uncertain = 0,
                notStarted = 3,
                code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
            ),
            result.counts,
        )
        val persisted = outcomes.single()
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, persisted.status)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED.name, persisted.errorCode)
        assertEquals(1, persisted.failedCount)
    }

    @Test
    fun `user cancellation cancels workerScope and counts only post-rename lanes as uncertain`() = runBlocking {
        val actions = prepareActions(5)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { outcomes.add(secondArg()) }
        val entered = AtomicInteger(0)
        val threeReady = CompletableDeferred<Unit>()
        val cancelledLanes = AtomicInteger(0)
        val neverCompletes = CompletableDeferred<Unit>()

        val sut = createExecutor(clients, onDelete = { _, path ->
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            attempt.renameMayHaveRun = (path == "videos/f1.mp4")
            if (entered.incrementAndGet() >= DELETE_MAX_CONCURRENCY) threeReady.complete(Unit)
            try {
                neverCompletes.await()
            } catch (e: CancellationException) {
                cancelledLanes.incrementAndGet()
                throw e
            }
        })

        val caught = CompletableDeferred<Throwable?>()
        val runJob = launch {
            val err = runCatching { sut.executeDeleteRunLocked(1L, actions) }.exceptionOrNull()
            caught.complete(err)
        }
        withTimeout(5_000L) { threeReady.await() }
        runJob.cancel(CancellationException("user stop"))
        val err = withTimeout(5_000L) { caught.await() }

        assertTrue(err is CancellationException)
        assertEquals(DELETE_MAX_CONCURRENCY, cancelledLanes.get())
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(1, publisher.value.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, publisher.value.remoteDeleteReviewCode)
        assertTrue(publisher.value.activeDeletes.isEmpty())
        assertEquals(SyncOutcome.Status.CANCELLED, outcomes.single().status)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED.name, outcomes.single().errorCode)
        assertTrue(clients.all { it.disconnectCount.get() == 1 })
    }

    @Test
    fun `plain pre-rename failure continues other lanes and audit buffer flushes at 64`() = runBlocking {
        val actions = prepareActions(70)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val batches = captureAuditBatches()

        val sut = createExecutor(clients, onDelete = { _, path ->
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            attempt.renameMayHaveRun = false
            if (path == "videos/f3.mp4") {
                throw SyncException(SyncErrorCode.TIMEOUT, SyncOperation.DELETE)
            }
        })

        val result = sut.executeDeleteRunLocked(1L, actions)

        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(done = 69, failed = 1, uncertain = 0, notStarted = 0), result.counts)
        assertNull(result.counts.code)
        assertEquals(2, batches.size)
        assertEquals(DELETE_AUDIT_LOG_FLUSH_THRESHOLD, batches[0].size)
        assertEquals(6, batches[1].size)
        assertEquals(
            listOf(SyncFailureItem("f3.mp4", SyncErrorCode.TIMEOUT, SyncActionType.DELETE_BOTH)),
            publisher.value.failures,
        )
    }

    @Test
    fun `DeleteAuthorizations supports concurrent add and single-use consume`() = runBlocking {
        val auths = DeleteAuthorizations()
        val count = 120
        val actions = (1..count).map { i -> SyncAction(SyncActionType.DELETE_BOTH, "v$i.mp4", 1L, 0L) }
        val row = VideoItemEntity(
            id = 1L,
            syncRelationId = 1L,
            relativePath = "v.mp4",
            fileName = "v.mp4",
            fileSize = 1L,
        )
        actions.forEach { auths.add(it, DeleteAuthorization(endpoint, row, it.relativePath, "s")) }

        val consumed = AtomicInteger(0)
        val workers = (1..4).map {
            async(Dispatchers.Default) {
                for (a in actions) {
                    if (auths.consume(a) != null) consumed.incrementAndGet()
                }
            }
        }
        workers.forEach { it.await() }

        assertEquals(count, consumed.get())
        assertTrue(actions.all { auths.consume(it) == null })
    }
}

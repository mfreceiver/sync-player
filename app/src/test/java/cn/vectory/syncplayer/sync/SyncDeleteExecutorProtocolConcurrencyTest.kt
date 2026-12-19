package cn.vectory.syncplayer.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import cn.vectory.syncplayer.sync.smb.SmbContextFactory
import cn.vectory.syncplayer.sync.smb.SmbFileClient
import cn.vectory.syncplayer.sync.smb.SmbFileFactory
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jcifs.smb.SmbFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.nio.file.Files
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SyncDeleteExecutorProtocolConcurrencyTest {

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

    private class FakeQuarantineClient(
        val id: Int,
        private val onDelete: suspend (FakeQuarantineClient, String) -> Unit = { _, _ -> },
    ) : RemoteFileClient, QuarantinedRemoteDelete {
        val connectCount = AtomicInteger(0)
        val disconnectCount = AtomicInteger(0)
        val prepareCount = AtomicInteger(0)
        val deleteCount = AtomicInteger(0)

        override suspend fun connect(source: SyncSource, remotePath: String) {
            connectCount.incrementAndGet()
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
        }

        override suspend fun close() = disconnect()
        override suspend fun verifyDeleteQuarantineClean() {
            prepareCount.incrementAndGet()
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

    private class SharedSmbQuarantineHarness(
        private val root: String,
        private val preSeededBlocked: Boolean = false,
        private val postStatDelayMs: Long = 20L,
    ) {
        val inFlightQuarantine: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val createdDirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
            add("${root}$QUARANTINE_DIRECTORY/")
        }
        val quarantineCheckCount = AtomicInteger(0)
        val mkdirCount = AtomicInteger(0)
        val checkedWhileInFlight = AtomicBoolean(false)
        val renamedCount = AtomicInteger(0)
        val deletedCount = AtomicInteger(0)
        private val urlByMock: MutableMap<SmbFile, String> =
            Collections.synchronizedMap(IdentityHashMap())

        val smbFileFactory: SmbFileFactory = SmbFileFactory { url, _ ->
            when {
                url == root -> mockk(relaxed = true) { every { exists() } returns true }
                url.startsWith("${root}$QUARANTINE_DIRECTORY/") && url.endsWith("/") -> createQuarantineDir(url)
                url.startsWith("${root}$QUARANTINE_DIRECTORY/") -> createIsolatedFile(url)
                else -> createOriginalFile()
            }
        }

        private fun createQuarantineDir(dirUrl: String): SmbFile = mockk(relaxed = true) {
            every { exists() } answers { dirUrl in createdDirs }
            every { isDirectory } answers { dirUrl in createdDirs }
            every { mkdir() } answers {
                mkdirCount.incrementAndGet()
                createdDirs.add(dirUrl)
            }
            every { listFiles() } answers {
                quarantineCheckCount.incrementAndGet()
                val directFiles = inFlightQuarantine.filter { fileUrl ->
                    fileUrl.startsWith(dirUrl) && '/' !in fileUrl.removePrefix(dirUrl)
                }
                val directSubdirs = createdDirs.filter { subUrl ->
                    subUrl != dirUrl && subUrl.startsWith(dirUrl) &&
                        subUrl.removePrefix(dirUrl).trimEnd('/').none { ch -> ch == '/' }
                }
                when {
                    directFiles.isNotEmpty() -> {
                        checkedWhileInFlight.set(true)
                        directFiles.map { fileUrl -> createIsolatedFile(fileUrl) }.toTypedArray()
                    }
                    preSeededBlocked && dirUrl == "${root}$QUARANTINE_DIRECTORY/" -> {
                        arrayOf(mockk(relaxed = true) { every { isDirectory } returns false })
                    }
                    else -> directSubdirs.map { subUrl -> createQuarantineDir(subUrl) }.toTypedArray()
                }
            }
        }

        private fun createOriginalFile(): SmbFile = mockk(relaxed = true) {
            every { isFile } returns true
            every { length() } returns FILE_SIZE
            every { lastModified } returns FILE_MTIME
            every { renameTo(any(), false) } answers {
                val dest = firstArg<SmbFile>()
                val destUrl = checkNotNull(urlByMock[dest])
                renamedCount.incrementAndGet()
                inFlightQuarantine.add(destUrl)
            }
        }

        private fun createIsolatedFile(url: String): SmbFile = mockk<SmbFile>(relaxed = true).also { file ->
            urlByMock[file] = url
            every { file.isFile } answers {
                if (postStatDelayMs > 0L) Thread.sleep(postStatDelayMs)
                true
            }
            every { file.length() } returns FILE_SIZE
            every { file.lastModified } returns FILE_MTIME
            every { file.delete() } answers {
                inFlightQuarantine.remove(url)
                deletedCount.incrementAndGet()
            }
        }
    }

    private fun stubOnlineContext() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun prepareActions(
        protocol: SyncProtocol,
        count: Int,
        remotePath: String = "/share/remote",
    ): List<SyncAction> {
        val relation = SyncRelation(
            id = 1L,
            name = "r",
            syncSourceId = 10L,
            remotePath = remotePath,
            localBasePath = "videos",
        )
        val source = SyncSource(
            id = 10L,
            name = "s",
            protocol = protocol,
            host = "h",
            port = if (protocol == SyncProtocol.SMB) 445 else 22,
            username = "u",
            password = "p",
        )
        val endpoint = DeleteEndpoint.from(source, "rev-1", relation)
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
                fileSize = FILE_SIZE,
                remoteModifiedTime = FILE_MTIME,
                dateSynced = 1L,
            )
            val action = SyncAction(SyncActionType.DELETE_BOTH, rel, FILE_SIZE, FILE_MTIME)
            coEvery { videoRepository.getById(rowId) } returns row
            coEvery { videoRepository.getByRelativePathAndRelationId(rel, 1L) } returns row
            coEvery { playbackRepository.getByVideoId(rowId) } returns
                PlaybackRecordEntity(videoItemId = rowId, isTrashed = true)
            authorizations.add(action, DeleteAuthorization(endpoint, row, "videos/$rel", "scan"))
            action
        }
    }

    private fun createExecutor(factory: RemoteFileClientFactory): SyncDeleteExecutor = SyncDeleteExecutor(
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

    @Test
    fun `deleteLaneCount returns 3 for SFTP and 1 for SMB`() {
        assertEquals(DELETE_MAX_CONCURRENCY, deleteLaneCount(SyncProtocol.SFTP))
        assertEquals(DELETE_SMB_CONCURRENCY, deleteLaneCount(SyncProtocol.SMB))
        assertEquals(1, deleteLaneCount(SyncProtocol.SMB))
    }

    @Test
    fun `SMB target creates single remote client and runs deletions with peak concurrency of 1`() = runBlocking {
        val actions = prepareActions(SyncProtocol.SMB, count = 5)
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val nextId = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val consumerIds = ConcurrentHashMap.newKeySet<Int>()
        val batches = Collections.synchronizedList(mutableListOf<List<SyncLogEntity>>())
        coEvery { syncLogRepository.logAll(any()) } coAnswers { batches.add(firstArg<List<SyncLogEntity>>().toList()) }

        val factory = mockk<RemoteFileClientFactory>()
        every { factory.create(SyncProtocol.SMB) } answers {
            FakeQuarantineClient(nextId.getAndIncrement()) { client, _ ->
                consumerIds.add(client.id)
                val now = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(now, ::maxOf)
                delay(15L)
                inFlight.decrementAndGet()
            }.also(clients::add)
        }

        val result = withTimeout(5_000L) { createExecutor(factory).executeDeleteRunLocked(1L, actions) }

        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 5, failed = 0, uncertain = 0, notStarted = 0), result.counts)
        verify(exactly = 1) { factory.create(SyncProtocol.SMB) }
        assertEquals(1, clients.size)
        assertEquals(setOf(0), consumerIds)
        assertEquals(1, peakInFlight.get())
        assertEquals(1, clients.single().prepareCount.get())
        assertEquals(5, clients.single().deleteCount.get())
        assertEquals(1, clients.single().disconnectCount.get())
        assertEquals(1, batches.size)
        assertEquals(5, batches.single().size)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertNull(publisher.value.remoteDeleteReviewCode)
        assertTrue(publisher.value.activeDeletes.isEmpty())
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.SUCCESS)) }
    }

    @Test
    fun `SFTP target still creates three remote clients and reaches peak concurrency of 3`() = runBlocking {
        val actions = prepareActions(SyncProtocol.SFTP, count = 5, remotePath = "/remote")
        val clients = Collections.synchronizedList(mutableListOf<FakeQuarantineClient>())
        val nextId = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val consumerIds = ConcurrentHashMap.newKeySet<Int>()
        val threeActive = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<Unit>()

        val factory = mockk<RemoteFileClientFactory>()
        every { factory.create(SyncProtocol.SFTP) } answers {
            FakeQuarantineClient(nextId.getAndIncrement()) { client, _ ->
                consumerIds.add(client.id)
                val now = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(now, ::maxOf)
                if (now >= DELETE_MAX_CONCURRENCY) threeActive.complete(Unit)
                releaseAll.await()
                inFlight.decrementAndGet()
            }.also(clients::add)
        }

        val job = async { createExecutor(factory).executeDeleteRunLocked(1L, actions) }
        withTimeout(5_000L) { threeActive.await() }
        releaseAll.complete(Unit)
        val result = withTimeout(5_000L) { job.await() }

        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 5, failed = 0, uncertain = 0, notStarted = 0), result.counts)
        verify(exactly = DELETE_MAX_CONCURRENCY) { factory.create(SyncProtocol.SFTP) }
        assertEquals(DELETE_MAX_CONCURRENCY, clients.size)
        assertEquals(setOf(0, 1, 2), consumerIds)
        assertEquals(DELETE_MAX_CONCURRENCY, peakInFlight.get())
        assertTrue(clients.all { it.prepareCount.get() == 1 && it.disconnectCount.get() == 1 })
    }

    @Test
    fun `SMB healthy batch never checks quarantine between rename and delete and finishes without block`() =
        runBlocking {
            stubOnlineContext()
            val actions = prepareActions(SyncProtocol.SMB, count = 5)
            val harness = SharedSmbQuarantineHarness(root = "smb://h/share/remote/", postStatDelayMs = 20L)
            val createdClients = AtomicInteger(0)
            val factory = mockk<RemoteFileClientFactory>()
            every { factory.create(SyncProtocol.SMB) } answers {
                createdClients.incrementAndGet()
                SmbFileClient(
                    context = context,
                    smbFileFactory = harness.smbFileFactory,
                    smbContextFactory = SmbContextFactory { _, _ -> mockk(relaxed = true) },
                    ioDispatcher = Dispatchers.IO,
                )
            }

            val result = withTimeout(5_000L) { createExecutor(factory).executeDeleteRunLocked(1L, actions) }

            assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
            assertEquals(RunCounts(done = 5, failed = 0, uncertain = 0, notStarted = 0), result.counts)
            assertNull(result.counts.code)
            assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
            assertNull(publisher.value.remoteDeleteReviewCode)
            assertEquals(1, createdClients.get())
            verify(exactly = 1) { factory.create(SyncProtocol.SMB) }
            assertFalse(harness.checkedWhileInFlight.get())
            // 1 次阶段 A 根只读校验 + 1 次 lane-0 复核 + 5 次逐文件 lane-0 空目录校验，均在单 lane 内早于下一次 rename 发生。
            assertEquals(7, harness.quarantineCheckCount.get())
            assertEquals(5, harness.renamedCount.get())
            assertEquals(5, harness.deletedCount.get())
            assertTrue(harness.inFlightQuarantine.isEmpty())
        }

    @Test
    fun `SMB prepare SCAN_QUARANTINE_BLOCKED fails stage with zero deletes and single client`() = runBlocking {
        stubOnlineContext()
        val actions = prepareActions(SyncProtocol.SMB, count = 4)
        val harness = SharedSmbQuarantineHarness(
            root = "smb://h/share/remote/",
            preSeededBlocked = true,
            postStatDelayMs = 0L,
        )
        val createdClients = AtomicInteger(0)
        val factory = mockk<RemoteFileClientFactory>()
        every { factory.create(SyncProtocol.SMB) } answers {
            createdClients.incrementAndGet()
            SmbFileClient(
                context = context,
                smbFileFactory = harness.smbFileFactory,
                smbContextFactory = SmbContextFactory { _, _ -> mockk(relaxed = true) },
                ioDispatcher = Dispatchers.IO,
            )
        }

        val result = withTimeout(5_000L) { createExecutor(factory).executeDeleteRunLocked(1L, actions) }

        assertEquals(SyncRunOutcome.FAILED, result.outcome)
        assertEquals(RunCounts(notStarted = 4, code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED), result.counts)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, publisher.value.remoteDeleteReviewCode)
        assertEquals(1, createdClients.get())
        verify(exactly = 1) { factory.create(SyncProtocol.SMB) }
        assertEquals(1, harness.quarantineCheckCount.get())
        assertEquals(0, harness.mkdirCount.get())
        assertEquals(0, harness.renamedCount.get())
        assertEquals(0, harness.deletedCount.get())
        coVerify(exactly = 1) { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) }
    }

    private class SharedSftpQuarantineHarness(
        remoteRoot: String,
        initialDirs: Set<String> = emptySet(),
        initialFiles: Set<String> = emptySet(),
        private val missingBarrierParticipants: Int = 0,
        private val onAfterRename:
            ((src: String, dst: String, dirs: MutableSet<String>, files: MutableSet<String>) -> Unit)? = null,
    ) {
        val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { addAll(initialDirs) }
        val files: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { addAll(initialFiles) }
        val callLog: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val missingRootReads = AtomicInteger(0)
        private val allSawMissing = CompletableDeferred<Unit>()
        private val quarantineRoot = "$remoteRoot/$QUARANTINE_DIRECTORY"

        private fun regularAttrs(): FileAttributes = mockk {
            every { type } returns FileMode.Type.REGULAR
            every { has(FileAttributes.Flag.SIZE) } returns true
            every { has(FileAttributes.Flag.ACMODTIME) } returns true
            every { size } returns FILE_SIZE
            every { mtime } returns FILE_MTIME / 1_000L
        }

        private fun dirAttrs(): FileAttributes = mockk {
            every { type } returns FileMode.Type.DIRECTORY
        }

        private fun info(name: String, isDir: Boolean): RemoteResourceInfo = mockk {
            every { this@mockk.name } returns name
            every { isDirectory } returns isDir
            every { attributes } returns if (isDir) dirAttrs() else regularAttrs()
        }

        fun createSftpClient(label: String): SFTPClient = mockk(relaxed = true) {
            every { lstat(any()) } answers {
                val path = firstArg<String>()
                callLog.add("$label:lstat:$path")
                when {
                    path in dirs -> dirAttrs()
                    path in files -> regularAttrs()
                    path == quarantineRoot -> {
                        val seen = missingRootReads.incrementAndGet()
                        if (missingBarrierParticipants > 0) {
                            if (seen >= missingBarrierParticipants) allSawMissing.complete(Unit)
                            runBlocking { withTimeout(5_000L) { allSawMissing.await() } }
                        }
                        throw SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
                    }
                    else -> throw SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
                }
            }
            every { ls(any()) } answers {
                val dir = firstArg<String>().trimEnd('/')
                callLog.add("$label:ls:$dir")
                val prefix = "$dir/"
                val childDirs = dirs.filter { dirPath ->
                    dirPath.startsWith(prefix) && '/' !in dirPath.removePrefix(prefix)
                }.map { dirPath -> info(dirPath.removePrefix(prefix), isDir = true) }
                val childFiles = files.filter { filePath ->
                    filePath.startsWith(prefix) && '/' !in filePath.removePrefix(prefix)
                }.map { filePath -> info(filePath.removePrefix(prefix), isDir = false) }
                childDirs + childFiles
            }
            every { mkdir(any()) } answers {
                val path = firstArg<String>()
                callLog.add("$label:mkdir:$path")
                if (!dirs.add(path)) {
                    throw SFTPException(Response.StatusCode.FAILURE, "already exists")
                }
            }
            every { rename(any(), any()) } answers {
                val src = firstArg<String>()
                val dst = secondArg<String>()
                callLog.add("$label:rename:$src->$dst")
                files.remove(src)
                files.add(dst)
                onAfterRename?.invoke(src, dst, dirs, files)
            }
            every { rm(any()) } answers {
                val path = firstArg<String>()
                callLog.add("$label:rm:$path")
                files.remove(path)
            }
        }
    }

    /** 所有 lane 共享同一个 [harness] 的远端状态；每次 create() 发一条新的 SFTP 会话。 */
    private fun sharedSftpFactory(
        harness: SharedSftpQuarantineHarness,
        failSiblingLanes: Boolean = false,
    ): RemoteFileClientFactory {
        val nextLane = AtomicInteger(0)
        return mockk {
            every { create(SyncProtocol.SFTP) } answers {
                val label = "lane${nextLane.getAndIncrement()}"
                if (failSiblingLanes && label != "lane0") {
                    mockk<RemoteFileClient>(relaxed = true) {
                        coEvery { connect(any(), any()) } throws
                            SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
                    }
                } else {
                    val ssh = mockk<SSHClient>(relaxed = true) {
                        every { newSFTPClient() } returns harness.createSftpClient(label)
                    }
                    SftpFileClient(context, sshClientFactory = { ssh }, ioDispatcher = Dispatchers.IO)
                }
            }
        }
    }

    @Test
    fun `SFTP two lanes sharing missing quarantine dir both observe missing without mkdir race or Stage A mutation`() =
        runBlocking {
            val tempDir = Files.createTempDirectory("sftp-exec-mkdir-race-").toFile()
            try {
                stubOnlineContext()
                every { context.filesDir } returns tempDir
                val actions = prepareActions(SyncProtocol.SFTP, count = 2, remotePath = "/remote")
                val harness = SharedSftpQuarantineHarness(
                    remoteRoot = "/remote",
                    initialFiles = setOf("/remote/videos/f1.mp4", "/remote/videos/f2.mp4"),
                    missingBarrierParticipants = 2,
                )
                val factory = sharedSftpFactory(harness)

                val result = withTimeout(5_000L) {
                    createExecutor(factory).executeDeleteRunLocked(1L, actions, runId = "run-race")
                }

                assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
                assertEquals(RunCounts(done = 2, failed = 0, uncertain = 0, notStarted = 0), result.counts)
                assertNull(publisher.value.remoteDeleteReviewCode)
                // 2 Stage A read-only lstats (lane0 + lane1) + 1 lane0 lstat inside ensureDeleteQuarantineLanes
                assertEquals(3, harness.missingRootReads.get())
                // First mutation in callLog must come AFTER both lanes finished Stage A missing-root lstat.
                val firstMutationIdx = harness.callLog.indexOfFirst {
                    ":mkdir:" in it || ":rename:" in it || ":rm:" in it
                }
                val lane0StageALstatIdx = harness.callLog.indexOfFirst {
                    it == "lane0:lstat:/remote/$QUARANTINE_DIRECTORY"
                }
                val lane1StageALstatIdx = harness.callLog.indexOfFirst {
                    it == "lane1:lstat:/remote/$QUARANTINE_DIRECTORY"
                }
                assertTrue(lane0StageALstatIdx >= 0 && lane1StageALstatIdx >= 0)
                assertTrue(firstMutationIdx > maxOf(lane0StageALstatIdx, lane1StageALstatIdx))
                assertTrue(harness.callLog.none { it.startsWith("lane1:mkdir:") })
                assertTrue(harness.files.isEmpty())
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `SFTP Stage A with nested leftover performs zero mkdir rename or rm`() = runBlocking {
        val tempDir = Files.createTempDirectory("sftp-exec-stagea-ro-").toFile()
        try {
            stubOnlineContext()
            every { context.filesDir } returns tempDir
            val actions = prepareActions(SyncProtocol.SFTP, count = 2, remotePath = "/remote")
            val harness = SharedSftpQuarantineHarness(
                remoteRoot = "/remote",
                initialDirs = setOf(
                    "/remote/$QUARANTINE_DIRECTORY",
                    "/remote/$QUARANTINE_DIRECTORY/prev-run",
                    "/remote/$QUARANTINE_DIRECTORY/prev-run/lane-0",
                ),
                initialFiles = setOf(
                    "/remote/videos/f1.mp4",
                    "/remote/videos/f2.mp4",
                    "/remote/$QUARANTINE_DIRECTORY/prev-run/lane-0/leftover.tmp",
                ),
            )
            val factory = sharedSftpFactory(harness)

            val result = withTimeout(5_000L) {
                createExecutor(factory).executeDeleteRunLocked(1L, actions, runId = "run-stagea-blocked")
            }

            assertEquals(SyncRunOutcome.FAILED, result.outcome)
            assertEquals(RunCounts(notStarted = 2, code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED), result.counts)
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, publisher.value.remoteDeleteReviewCode)
            assertTrue(
                "Stage A failure must emit zero remote mutations: ${harness.callLog}",
                harness.callLog.none { ":mkdir:" in it || ":rename:" in it || ":rm:" in it },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SFTP external file planted in lane subdir mid-batch halts subsequent item with SCAN_QUARANTINE_BLOCKED`() =
        runBlocking {
            val tempDir = Files.createTempDirectory("sftp-exec-midbatch-").toFile()
            try {
                stubOnlineContext()
                every { context.filesDir } returns tempDir
                val actions = prepareActions(SyncProtocol.SFTP, count = 3, remotePath = "/remote")
                val planted = AtomicBoolean(false)
                val harness = SharedSftpQuarantineHarness(
                    remoteRoot = "/remote",
                    initialDirs = setOf("/remote/$QUARANTINE_DIRECTORY"),
                    initialFiles = setOf(
                        "/remote/videos/f1.mp4",
                        "/remote/videos/f2.mp4",
                        "/remote/videos/f3.mp4",
                    ),
                    onAfterRename = { _, dst, _, files ->
                        if (planted.compareAndSet(false, true)) {
                            val laneDir = dst.substringBeforeLast("/")
                            files.add("$laneDir/external-unknown-file")
                        }
                    },
                )
                val factory = sharedSftpFactory(harness, failSiblingLanes = true)

                val result = withTimeout(10_000L) {
                    createExecutor(factory).executeDeleteRunLocked(1L, actions, runId = "run-midbatch")
                }

                assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
                assertEquals(
                    RunCounts(
                        done = 1,
                        failed = 1,
                        uncertain = 0,
                        notStarted = 1,
                        code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
                    ),
                    result.counts,
                )
                assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, publisher.value.remoteDeleteReviewCode)
                // Only f1 was renamed; f2 was blocked BEFORE rename and f3 was halted (notStarted).
                assertEquals(1, harness.callLog.count { ":rename:" in it })
                assertTrue("/remote/videos/f2.mp4" in harness.files)
                assertTrue("/remote/videos/f3.mp4" in harness.files)
            } finally {
                tempDir.deleteRecursively()
            }
        }

    private companion object {
        const val FILE_SIZE = 100L
        const val FILE_MTIME = 1_000L
    }
}

package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncOutcome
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
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 阶段 3 统一执行编排测试：
 *  - 同一 RunKey 串行执行 DELETE_BOTH → DELETE_LOCAL → DOWNLOAD；
 *  - DELETE_BOTH 熔断 / 阶段失败 / 非熔断部分失败均保守短路，不进入镜像清理与下载；
 *  - DELETE_BOTH 成功后下载预检取消 / 抛普通异常时按 RunKey 终结进度帧、保留已完成删除数、允许再次扫描；
 *  - DELETE_BOTH 部分完成后抛普通异常时，进度、lastSync 快照与 RunKey 回执由同一组运行计数归为 PARTIAL_FAILED
 *    （逐项失败转计数的普通部分失败同样归 PARTIAL_FAILED 并短路后续阶段；Error 致命兜底仍按既有契约为 FAILED）；
 *  - 授权/身份不符 → FAILED + reviewRequired，零破坏性调用；
 *  - 取消优先传播（CE-first）且进度收敛至 CANCELLED，pending 行清净。
 */
class SyncEngineUnifiedOrchestrationTest {

    private val repository = mockk<VideoRepository>()
    private val playback = mockk<PlaybackRepository>()
    private val relations = mockk<SyncRelationRepository>(relaxed = true)
    private val sources = mockk<SyncSourceRepository>()
    private val logs = mockk<SyncLogRepository>(relaxed = true)
    private val videoMeta = mockk<VideoMetadataExtractor>(relaxed = true)
    private val imageMeta = mockk<ImageMetadataExtractor>(relaxed = true)
    private val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    private val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
    private val paths = StoragePaths(mockk(relaxed = true))
    private val context = mockk<Context>(relaxed = true)
    private val port = mockk<SyncStoragePort>()
    private val pending = mockk<PendingSyncActionDao>(relaxed = true)
    private val dispatcher = StandardTestDispatcher()

    private var persisted = emptyList<PendingSyncActionEntity>()
    private var nextRowId = 0L
    private var relation = SyncRelation(id = 1L, name = "r", syncSourceId = 2L, remotePath = "/", localBasePath = "")
    private val source = SyncSource(
        id = 2L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p",
    )
    private var revision = "rev-1"

    private lateinit var engine: SyncEngine

    private val trashedRow1 = VideoItemEntity(
        id = 7L, syncRelationId = 1L, relativePath = "trash1.mp4",
        fileName = "trash1.mp4", fileSize = 10L, remoteModifiedTime = 1000L,
    )
    private val trashedRow2 = VideoItemEntity(
        id = 8L, syncRelationId = 1L, relativePath = "trash2.mp4",
        fileName = "trash2.mp4", fileSize = 12L, remoteModifiedTime = 1200L,
    )
    private val mirrorLocalRow = VideoItemEntity(
        id = 9L, syncRelationId = 1L, relativePath = "orphan.mp4",
        fileName = "orphan.mp4", fileSize = 15L, remoteModifiedTime = 1500L,
    )

    @Before
    fun setUp() {
        persisted = emptyList()
        nextRowId = 0L
        revision = "rev-1"
        relation = SyncRelation(id = 1L, name = "r", syncSourceId = 2L, remotePath = "/", localBasePath = "")

        coEvery { relations.getById(1L) } coAnswers { relation }
        coEvery { sources.getById(2L) } returns source
        coEvery { sources.getByIdWithRevision(2L) } coAnswers { source to revision }
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns null
        every { port.isVolumeAvailable(any()) } returns true
        every { port.isExternalVolume(any()) } returns false
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)

        coEvery { pending.replaceForRelation(1L, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { row -> row.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1L) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1L) } coAnswers { persisted = emptyList() }
        coEvery { pending.getPendingByRelationId(1L) } coAnswers {
            persisted.filter { row -> row.status == "PENDING" }
        }
        coEvery { pending.markRunning(1L) } coAnswers { persisted = persisted.withStatus("PENDING", "RUNNING") }
        coEvery { pending.markCompleted(1L) } coAnswers { persisted = persisted.withStatus("RUNNING", "COMPLETED") }
        coEvery { pending.markFailed(1L) } coAnswers { persisted = persisted.withStatus("RUNNING", "FAILED") }
        coEvery { pending.markCancelled(1L) } coAnswers { persisted = persisted.withStatus("RUNNING", "CANCELLED") }

        engine = SyncEngine(
            sources, relations, repository, playback, logs, videoMeta, imageMeta,
            pending, factory, paths, context, dispatcher, port,
        )
    }

    private fun snapshotOf(row: VideoItemEntity): RemovalSnapshot =
        (classifyRemovalRef(row, null) as RefResolution.Ready).snapshot

    private suspend fun queueThreeCategoryPlan(
        includeSecondTrashed: Boolean = false,
        includeDownload: Boolean = true,
        includeMirrorDelete: Boolean = true,
    ): Pair<PendingSyncTask, RunKey> {
        val localRows = buildList {
            add(trashedRow1)
            if (includeSecondTrashed) add(trashedRow2)
            if (includeMirrorDelete) add(mirrorLocalRow)
        }
        val trashedRecords = buildList {
            add(PlaybackRecordEntity(videoItemId = trashedRow1.id, isTrashed = true))
            if (includeSecondTrashed) add(PlaybackRecordEntity(videoItemId = trashedRow2.id, isTrashed = true))
        }
        val remoteFiles = buildList {
            add(RemoteFile(trashedRow1.relativePath, trashedRow1.fileName, false, trashedRow1.fileSize, 1000L))
            if (includeSecondTrashed) {
                add(RemoteFile(trashedRow2.relativePath, trashedRow2.fileName, false, trashedRow2.fileSize, 1200L))
            }
            if (includeDownload) {
                add(RemoteFile("new.mp4", "new.mp4", false, 20L, 2000L))
            }
        }

        coEvery { repository.getBySyncRelationId(1L) } returns localRows
        coEvery { playback.getTrashed() } returns trashedRecords
        for (row in localRows) {
            coEvery { repository.getByRelativePathAndRelationId(row.relativePath, 1L) } returns row
            coEvery { port.probeFinalized(row.id, row.fileSize) } returns MediaProbeState.VALID
            coEvery { port.resolveRemovalRef(row.id) } returns RefResolution.Ready(snapshotOf(row))
        }
        coEvery { repository.getByRelativePathAndRelationId("new.mp4", 1L) } returns null
        coEvery { playback.getByVideoId(trashedRow1.id) } returns trashedRecords[0]
        if (includeSecondTrashed) {
            coEvery { playback.getByVideoId(trashedRow2.id) } returns trashedRecords[1]
        }
        coEvery { playback.getByVideoId(mirrorLocalRow.id) } returns null
        coEvery { client.listFiles("/") } returns remoteFiles
        coEvery { client.probePresence(mirrorLocalRow.relativePath) } returns RemotePresence.ProvenAbsent

        val review = engine.dryRunReview(1L)
        val allActions = review.toDownload + review.toDelete + review.toDeleteBoth
        val key = RunKey(1L)
        val task = PendingSyncTask(
            relationId = 1L,
            relationName = relation.name,
            localBasePath = relation.localBasePath,
            toDownload = review.toDownload,
            toDelete = review.toDelete,
            toDeleteBoth = review.toDeleteBoth,
        ).also {
            it.runKey = key
            it.confirmedPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review.evidence), allActions)
        }
        engine.setPendingTask(task)
        return task to key
    }

    private fun stubSuccessfulExecution(events: MutableList<String>) {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } coAnswers {
            events.add("DELETE_BOTH:${firstArg<String>()}")
        }
        coEvery { port.removeConfirmedFiles(any()) } coAnswers {
            val expected = firstArg<RemovalSnapshot>()
            if (expected.ref.id == mirrorLocalRow.id) {
                events.add("DELETE_LOCAL:${mirrorLocalRow.relativePath}")
            }
            DeleteOutcome.Removed
        }
        coEvery { repository.deleteMediaRecord(any()) } returns Unit
        coEvery { repository.upsert(any()) } returns 20L
        val attempt = SyncWriteAttempt(SyncStorageRef(20L, "internal", plainSize = 20L), "attempt-new")
        coEvery { port.newAttempt(20L, SyncVolumeTarget.INTERNAL, 20L) } returns attempt
        coEvery { port.openWriteSink(attempt) } answers { ByteArrayOutputStream() }
        coEvery {
            client.downloadConfirmedTo("new.mp4", RemoteDownloadVersion(20L, 2000L), any(), any())
        } coAnswers {
            events.add("DOWNLOAD:new.mp4")
            true
        }
        coEvery { port.finalize(attempt) } returns true
        coEvery { port.verifyReadable(attempt) } returns Unit
        coEvery { port.updateSyncStorageMetadata(attempt, null, 20L, 2000L, any()) } returns 1
    }

    @Test
    fun unifiedRunExecutesDeleteBothThenMirrorRemovalThenDownload() = runTest(dispatcher) {
        val (task, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        val frames = mutableListOf<SyncProgress>()
        engine.progressPublisher.frameWriteProbe = { point, frame ->
            if (point == SyncProgressPublisher.FrameWritePoint.AFTER_WRITE) frames.add(frame)
        }

        val (returnedTask, success) = engine.consumeAndExecute(key)

        assertEquals(task, returnedTask)
        assertTrue(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4", "DELETE_LOCAL:orphan.mp4", "DOWNLOAD:new.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertEquals(RunCounts(done = 3), receipt.counts)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertEquals(SyncPhase.COMPLETED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(3, engine.progress.value.completedFiles)
        assertEquals(3, engine.progress.value.totalFiles)
        val firstDeleting = frames.indexOfFirst { it.phase == SyncPhase.DELETING && it.isRunning && it.totalFiles == 3 }
        val firstDownloading = frames.indexOfFirst {
            it.phase == SyncPhase.DOWNLOADING && it.isRunning && it.completedFiles == 2
        }
        assertTrue("DELETING frame must precede DOWNLOADING frame: $frames", firstDeleting >= 0)
        assertTrue(
            "DOWNLOADING frame must start after DELETE_BOTH+DELETE_LOCAL: $frames",
            firstDownloading > firstDeleting,
        )
    }

    @Test
    fun mirrorRemovalHoldsWhenDownloadTargetDriftedBeforeRun() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        // 远端在执行镜像清理的完整复核扫描前已漂移：下载目标大小变更 → DELETE_LOCAL 必须 fail-closed 扣住
        coEvery { client.listFiles("/") } returns listOf(
            RemoteFile("new.mp4", "new.mp4", false, 999L, 2000L),
        )

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4", "DOWNLOAD:new.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertEquals(
            RunCounts(done = 2, held = 1, code = SyncErrorCode.SCAN_INCOMPLETE),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        coVerify(exactly = 0) { port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id }) }
    }

    @Test
    fun uncertainDeleteBothHaltsAndShortCircuitsDownloadAndMirrorRemoval() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan(includeSecondTrashed = true)
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        coEvery { client.quarantineAndDelete("trash1.mp4", any(), any(), any(), any()) } throws
            SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        assertEquals(emptyList<String>(), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertEquals(
            RunCounts(
                done = 0,
                held = 1,
                failed = 0,
                uncertain = 1,
                notStarted = 2,
                code = SyncErrorCode.REMOTE_DELETE_FAILED,
            ),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.newAttempt(any(), any(), any())
            port.removeConfirmedFiles(any())
        }
    }

    @Test
    fun stageAQuarantineBlockedFailsWithoutDeletingOrDownloading() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        coEvery { client.verifyDeleteQuarantineClean() } throws
            SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertEquals(
            RunCounts(notStarted = 3, code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
            receipt.counts,
        )
        assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        coVerify(exactly = 0) {
            client.quarantineAndDelete(any(), any(), any(), any(), any())
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.newAttempt(any(), any(), any())
        }
    }

    @Test
    fun cancellationDuringDeleteBothPropagatesAndSkipsDownload() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val cancellation = CancellationException("user-cancel")
        coEvery { client.quarantineAndDelete("trash1.mp4", any(), any(), any(), any()) } throws cancellation

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        val rootCause = generateSequence(thrown) { it.cause?.takeIf { c -> c !== it } }.last()
        assertSame(cancellation, rootCause)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, receipt.counts.code)
        assertEquals(1, receipt.counts.uncertain)
        assertEquals(2, receipt.counts.notStarted)
        assertEquals(SyncPhase.CANCELLED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.newAttempt(any(), any(), any())
        }
    }

    @Test
    fun nonHaltingLocalDeleteFailureShortCircuitsDownloadWithClassifiedCounts() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan(includeSecondTrashed = true)
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        coEvery { port.removeConfirmedFiles(match { it.ref.id == trashedRow2.id }) } returns
            DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR)

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4", "DELETE_BOTH:trash2.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertEquals(
            RunCounts(done = 1, held = 1, failed = 1, uncertain = 0, notStarted = 1),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.newAttempt(any(), any(), any())
            port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id })
        }
    }

    @Test
    fun restoredTrashedItemBeforeRunFailsWithReviewRequiredAndZeroDestructiveCalls() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        coEvery { playback.getByVideoId(trashedRow1.id) } returns
            PlaybackRecordEntity(videoItemId = trashedRow1.id, isTrashed = false)

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertTrue(receipt.reviewRequired)
        assertEquals(RunCounts(notStarted = 3), receipt.counts)
        coVerify(exactly = 0) {
            client.quarantineAndDelete(any(), any(), any(), any(), any())
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.newAttempt(any(), any(), any())
            port.removeConfirmedFiles(any())
        }
    }

    @Test
    fun downloadPreflightFailureAfterDeleteBothPreservesPriorDoneCount() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(1L)

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertFalse(receipt.reviewRequired)
        assertEquals(
            RunCounts(
                done = 1,
                held = 1,
                failed = 0,
                uncertain = 0,
                notStarted = 1,
                code = SyncErrorCode.INSUFFICIENT_SPACE,
            ),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1, engine.progress.value.completedFiles)
        assertEquals(3, engine.progress.value.totalFiles)
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationDuringDownloadPreflightAfterDeleteBothTerminatesProgressAndAllowsRescan() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        val preflightEntered = CompletableDeferred<Unit>()
        val holdPreflight = CompletableDeferred<Unit>()
        coEvery { port.usableSpace(any()) } coAnswers {
            preflightEntered.complete(Unit)
            holdPreflight.await()
            SyncSpaceOutcome.Available(10_000_000L)
        }

        var caught: Throwable? = null
        val cancellation = CancellationException("cancel-during-preflight")
        val job = launch {
            caught = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()
        }
        advanceUntilIdle()
        preflightEntered.await()
        assertTrue("DELETE_BOTH 已完成且仍在运行中等待预检", engine.progress.value.isRunning)
        job.cancel(cancellation)
        job.join()

        assertTrue(caught is CancellationException)
        val rootCause = generateSequence(caught) { it.cause?.takeIf { c -> c !== it } }.last()
        assertSame(cancellation, rootCause)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4"), events)
        assertEquals(SyncPhase.CANCELLED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1, engine.progress.value.completedFiles)
        assertEquals(3, engine.progress.value.totalFiles)
        assertNull(engine.activeRunKey(1L))
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.CANCELLED, receipt.outcome)
        assertEquals(RunCounts(done = 1, notStarted = 2), receipt.counts)
        coVerify(exactly = 1) {
            relations.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.CANCELLED))
        }
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id })
        }

        // 终态已收敛且无残留运行键，下一次 dryRun 可正常启动。
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        val nextScan = engine.dryRunReview(1L)
        assertNull(nextScan.error)
        assertFalse(engine.progress.value.isRunning)
    }

    @Test
    fun plainExceptionDuringDownloadPreflightAfterDeleteBothTerminatesProgressAndAllowsRescan() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        val failure = IOException("statvfs-failed")
        coEvery { port.usableSpace(any()) } throws failure

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4"), events)
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1, engine.progress.value.completedFiles)
        assertEquals(3, engine.progress.value.totalFiles)
        assertNull(engine.activeRunKey(1L))
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertEquals(RunCounts(done = 1, notStarted = 2, code = SyncErrorCode.UNKNOWN), receipt.counts)
        coVerify(exactly = 1) {
            relations.updateLastSync(
                1L,
                SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, errorCode = SyncErrorCode.UNKNOWN.name),
            )
        }
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id })
        }

        // 终态已收敛且无残留运行键，可再次扫描。
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        val nextScan = engine.dryRunReview(1L)
        assertNull(nextScan.error)
        assertFalse(engine.progress.value.isRunning)
    }

    @Test
    fun partialDeleteBothFailureSettlesToPartialFailedAndSkipsFollowUpStages() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan(includeSecondTrashed = true)
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        coEvery { port.removeConfirmedFiles(match { it.ref.id == trashedRow2.id }) } returns
            DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR)

        val (_, success) = engine.consumeAndExecute(key)

        // 1 成功 1 失败：逐项失败转为 failed 计数（不设复核码），执行器正常交回而非抛异常；
        // 引擎按同一组计数把进度、回执统一归 PARTIAL_FAILED，并短路后续 DELETE_LOCAL / DOWNLOAD。
        assertFalse(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4", "DELETE_BOTH:trash2.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertEquals(
            RunCounts(done = 1, held = 1, failed = 1, uncertain = 0, notStarted = 1),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(1, engine.progress.value.completedFiles)
        assertEquals(4, engine.progress.value.totalFiles)
        coVerify(exactly = 0) {
            client.downloadConfirmedTo(any(), any(), any(), any())
            port.removeConfirmedFiles(match { it.ref.id == mirrorLocalRow.id })
        }
    }

    @Test
    fun fatalErrorInDownloadAfterDeleteBothAlignsProgressLastSyncAndReceiptToPartialFailed() = runTest(dispatcher) {
        val (_, key) = queueThreeCategoryPlan()
        val events = mutableListOf<String>()
        stubSuccessfulExecution(events)
        coEvery {
            client.downloadConfirmedTo("new.mp4", RemoteDownloadVersion(20L, 2000L), any(), any())
        } throws OutOfMemoryError("fatal-dl")

        val (_, success) = engine.consumeAndExecute(key)

        assertFalse(success)
        assertEquals(listOf("DELETE_BOTH:trash1.mp4", "DELETE_LOCAL:orphan.mp4"), events)
        val receipt = checkNotNull(engine.runReceipts.value[1L])
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, receipt.outcome)
        assertEquals(
            RunCounts(done = 2, notStarted = 1, code = SyncErrorCode.UNKNOWN),
            receipt.counts,
        )
        assertEquals(SyncPhase.PARTIAL_FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(2, engine.progress.value.completedFiles)
        assertEquals(3, engine.progress.value.totalFiles)
        coVerify(exactly = 1) {
            relations.updateLastSync(
                1L,
                SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, errorCode = SyncErrorCode.UNKNOWN.name),
            )
        }
    }

    private fun List<PendingSyncActionEntity>.withStatus(from: String, to: String): List<PendingSyncActionEntity> =
        map { if (it.status == from) it.copy(status = to) else it }
}

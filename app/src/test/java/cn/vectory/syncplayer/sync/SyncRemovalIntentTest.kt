package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.dao.SyncRelationDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.local.entity.SyncRelationEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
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
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal open class RemovalFixture {
    protected val repository = mockk<VideoRepository>()
    protected val playback = mockk<PlaybackRepository>()
    protected val relations = mockk<SyncRelationRepository>(relaxed = true)
    protected val sources = mockk<SyncSourceRepository>()
    protected val logs = mockk<SyncLogRepository>(relaxed = true)
    protected val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    protected val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
    protected val paths = StoragePaths(mockk(relaxed = true))
    protected val context = mockk<Context>(relaxed = true)
    protected val progress = SyncProgressPublisher()
    protected val port = mockk<SyncStoragePort>()
    protected val dispatcher = StandardTestDispatcher()
    protected val pending = mockk<PendingSyncActionDao>(relaxed = true)
    protected var persisted = emptyList<PendingSyncActionEntity>()
    protected var nextRowId = 0L
    protected var revision = "revision"
    protected val engine = SyncEngine(
        sources, relations, repository, playback, logs, mockk(), mockk(),
        pending, factory, paths, context, dispatcher, port,
    )
    protected val authorizations = DeleteAuthorizations()
    protected val executor = SyncDeleteExecutor(
        relations, sources, repository, playback, logs, factory, paths, context, progress, port, authorizations,
        ioDispatcher = dispatcher,
    )
    protected val row = VideoItemEntity(
        id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10,
    )
    protected val deleteBoth = SyncAction(SyncActionType.DELETE_BOTH, row.relativePath, row.fileSize)

    @Before
    fun setUp() {
        val relation = SyncRelation(id = 1, name = "r", syncSourceId = 2, remotePath = "/", localBasePath = "")
        val source = SyncSource(
            id = 2, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p",
        )
        coEvery { relations.getById(1) } returns relation
        coEvery { sources.getById(2) } returns source
        coEvery { sources.getByIdWithRevision(2) } coAnswers { source to revision }
        coEvery { pending.replaceForRelation(1, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { entry -> entry.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1) } coAnswers { persisted = emptyList() }
        coEvery { repository.getByRelativePathAndRelationId(row.relativePath, 1) } returns row
        coEvery { playback.getByVideoId(row.id) } returns PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        // 合并扫描（阶段 2）每次 dry run 都读回收站集合；默认空，需要回收站场景的用例自行覆盖。
        coEvery { playback.getTrashed() } returns emptyList()
        authorizations.add(
            deleteBoth, DeleteAuthorization(DeleteEndpoint.from(source, "revision", relation), row, "a.mp4", "scan"),
        )
    }

    protected fun snapshot(row: VideoItemEntity, dataset: String? = null): RemovalSnapshot =
        (classifyRemovalRef(row, dataset) as RefResolution.Ready).snapshot

    protected fun stubMirror(local: VideoItemEntity = row, dataset: String? = null) {
        coEvery { repository.getBySyncRelationId(1) } returns listOf(local, keptLocal)
        coEvery { port.probeFinalized(local.id, local.fileSize) } returns MediaProbeState.VALID
        coEvery { port.probeFinalized(keptLocal.id, keptLocal.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(local.id) } returns RefResolution.Ready(snapshot(local, dataset))
        every { port.isVolumeAvailable(local.volumeId) } returns true
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        // ADR-052：远端仍有一个已同步的媒体（根索引非空），待删行才可被证明缺席；删除不再看 probePresence。
        coEvery { client.listFiles("/") } returns listOf(keptRemote)
    }

    protected suspend fun queue(review: DryRunResult, confirmed: Boolean = true): RunKey {
        val key = RunKey(1)
        val task = PendingSyncTask(1, "r", "", review.toDownload, review.toDelete)
        task.runKey = key
        if (confirmed) {
            task.confirmedPlan = ConfirmedMirrorPlan(
                1, 1, checkNotNull(review.evidence), review.toDownload + review.toDelete,
            )
        }
        engine.setPendingTask(task)
        return key
    }

    protected fun counts(key: RunKey): RunCounts = checkNotNull(engine.runReceipts.value[key.relationId]).counts

    protected fun verifyNoDestructiveCalls() {
        coVerify(exactly = 0) {
            port.removeConfirmedFiles(any())
            port.removeLocalFiles(any(), any())
            repository.deleteMediaRecord(any())
            client.quarantineAndDelete(any(), any(), any(), any(), any())
        }
    }
}

internal class MirrorRemovalAuditTest : RemovalFixture() {
    @Test
    fun mirrorAuditFlushesInBatchesOf64AndOne() = runTest(dispatcher) {
        val rows = (1..65).map { row.copy(id = it.toLong(), relativePath = "$it.mp4", fileName = "$it.mp4") }
        rows.forEach { stubMirror(it) }
        coEvery { repository.getBySyncRelationId(1) } returns rows + keptLocal
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(any()) } returns Unit
        val batches = mutableListOf<List<SyncLogEntity>>()
        coEvery { logs.logAll(any()) } coAnswers { batches.add(firstArg<List<SyncLogEntity>>().toList()) }
        val key = queue(engine.dryRunReview(1))
        batches.clear()

        assertTrue(engine.consumeAndExecute(key).second)

        val audit = batches.map { batch ->
            batch.filter { it.action == "DELETE_LOCAL" && !it.dryRun }
        }.filter { it.isNotEmpty() }
        assertEquals(listOf(64, 1), audit.map { it.size })
        assertTrue(audit.flatten().all {
            it.relativePath.isEmpty() && it.fileSize == row.fileSize && it.status == "SUCCESS"
        })
    }

    @Test
    fun mirrorAuditFailureDoesNotChangeCommittedOutcome() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        coEvery { logs.logAll(any()) } throws IllegalStateException()
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit

        assertTrue(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).done)
        coVerify { logs.logAll(match { entries -> entries.any { it.action == "DELETE_LOCAL" && !it.dryRun } }) }
    }

    @Test
    fun mirrorAuditResourceFailureDoesNotStopNextRemoval() = runTest(dispatcher) {
        val next = row.copy(id = 8, relativePath = "b.mp4", fileName = "b.mp4")
        stubMirror(row)
        stubMirror(next)
        coEvery { repository.getBySyncRelationId(1) } returns listOf(row, next, keptLocal)
        val key = queue(engine.dryRunReview(1))
        val code = SyncErrorCode.STORAGE_ERROR
        every { context.getString(syncErrorResources(code).message) } throws IllegalStateException()
        coEvery { port.removeConfirmedFiles(any()) } answers {
            if (firstArg<RemovalSnapshot>().ref.id == row.id) DeleteOutcome.Failed(code) else DeleteOutcome.Removed
        }
        coEvery { repository.deleteMediaRecord(next.id) } returns Unit

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).done)
        assertEquals(1, counts(key).uncertain)
        coVerify(exactly = 1) { repository.deleteMediaRecord(next.id) }
        coVerify { logs.logAll(match { batch ->
            batch.map { it.status } == listOf("FAILED", "SUCCESS") && batch.first().errorMessage == null
        }) }
    }

    @Test
    fun mirrorAuditCancellationPreservesPrimaryError() = runTest(dispatcher) {
        val next = row.copy(id = 8, relativePath = "b.mp4", fileName = "b.mp4")
        stubMirror(row)
        stubMirror(next)
        coEvery { repository.getBySyncRelationId(1) } returns listOf(row, next, keptLocal)
        val key = queue(engine.dryRunReview(1))
        val primary = AssertionError()
        val cancellation = CancellationException()
        coEvery { port.removeConfirmedFiles(any()) } answers {
            if (firstArg<RemovalSnapshot>().ref.id == next.id) throw primary
            DeleteOutcome.Removed
        }
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit
        coEvery { logs.logAll(any()) } throws cancellation

        // The pipeline converts the winning Error to a failed run, while cancellation would escape.
        assertFalse(engine.consumeAndExecute(key).second)
        // withContext may recover the stack by copying the cancellation with its original cause.
        val suppressed = primary.suppressed.single()
        assertTrue(suppressed is CancellationException)
        assertSame(cancellation, generateSequence(suppressed) { it.cause }.last())
    }
}

internal class SyncRemovalIntentTest : RemovalFixture() {
    @Test
    fun remoteFailureSkipsLocal() = runTest(dispatcher) {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)

        assertFalse(executor.executeDeleteLocked(1, listOf(deleteBoth)))

        assertEquals(SyncPhase.PARTIAL_FAILED, progress.value.phase)
        assertEquals(1, progress.value.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, progress.value.remoteDeleteReviewCode)
        coVerify(exactly = 0) { port.removeLocalFiles(any(), any()); repository.deleteMediaRecord(any()) }
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun postRenameFailureStopsTheBatchAndKeepsBothLocalRows() = runTest(dispatcher) {
        val next = row.copy(id = 8, relativePath = "b.mp4", fileName = "b.mp4")
        val nextAction = SyncAction(SyncActionType.DELETE_BOTH, next.relativePath, next.fileSize)
        val endpoint = DeleteEndpoint.from(checkNotNull(sources.getById(2)), revision, checkNotNull(relations.getById(1)))
        authorizations.add(nextAction, DeleteAuthorization(endpoint, next, next.relativePath, "scan"))
        coEvery { repository.getByRelativePathAndRelationId(next.relativePath, 1) } returns next
        coEvery { playback.getByVideoId(next.id) } returns PlaybackRecordEntity(videoItemId = next.id, isTrashed = true)
        val renamed = mutableListOf<String>()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } coAnswers {
            val attempt = checkNotNull(currentCoroutineContext()[RemoteDeleteAttempt])
            attempt.renameMayHaveRun = false
            renamed.add(firstArg())
            attempt.renameMayHaveRun = true
            if (firstArg<String>() == row.relativePath) {
                throw SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE)
            }
        }
        coEvery { logs.logAll(any()) } throws IllegalStateException()
        coEvery { client.disconnect() } throws IllegalStateException()

        val result = executor.executeDeleteRunLocked(1, listOf(deleteBoth, nextAction))

        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(uncertain = 1, notStarted = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED), result.counts)
        assertEquals(listOf(row.relativePath), renamed)
        assertEquals(1, progress.value.uncertainFiles)
        assertEquals(0, progress.value.failedFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, progress.value.remoteDeleteReviewCode)
        coVerify(exactly = 0) { client.quarantineAndDelete(next.relativePath, any(), any(), any(), any()) }
        coVerify(exactly = 0) { port.removeLocalFiles(any(), any()); repository.deleteMediaRecord(any()) }
        coVerify(exactly = 1) {
            logs.logAll(match { entries ->
                entries.size == 1 && entries[0].action == "DELETE_BOTH" &&
                    entries[0].relativePath.isEmpty() && entries[0].status == "FAILED" &&
                    !entries[0].dryRun && entries[0].fileSize == row.fileSize &&
                    entries[0].errorMessage != null
            })
        }
    }

    @Test
    fun remoteAckInvalidLocalKeepsRow() = runTest(dispatcher) {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        coEvery { port.removeLocalFiles(row.id, RemovalIntent.BothEnds) } returns DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR)

        assertFalse(executor.executeDeleteLocked(1, listOf(deleteBoth)))

        assertEquals(SyncPhase.PARTIAL_FAILED, progress.value.phase)
        assertEquals(1, progress.value.failedFiles)
        coVerifyOrder { client.quarantineAndDelete(any(), any(), any(), any(), any()); port.removeLocalFiles(row.id, RemovalIntent.BothEnds) }
        coVerify(exactly = 0) { repository.deleteMediaRecord(any()) }
    }

    @Test
    fun mirrorUsesExactLocalSnapshotOnly() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit

        assertTrue(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).done)
        coVerify(exactly = 1) {
            port.removeConfirmedFiles(match { it.matches(snapshot(row)) })
            repository.deleteMediaRecord(row.id)
        }
        coVerify(exactly = 0) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        // ADR-052：镜像删除的缺席证明只来自完整根索引，不再逐个探测远端。
        coVerify(exactly = 0) { client.probePresence(any()) }
        // 干跑一次 + 尾扫一次，都是完整枚举（未配置扫描暂存时引擎直接走 listFiles）。
        coVerify(exactly = 2) { client.listFiles("/") }
    }

    @Test
    fun cancellationKeepsCommittedMirrorCountAndDistinguishesTheNextItem() = runTest(dispatcher) {
        val next = row.copy(id = 8, relativePath = "b.mp4", fileName = "b.mp4")
        for (inFileOperation in listOf(false, true)) {
            stubMirror(row)
            stubMirror(next)
            coEvery { repository.getBySyncRelationId(1) } returns listOf(row, next, keptLocal)
            val key = queue(engine.dryRunReview(1))
            val cancellation = CancellationException()
            // ADR-052：远端缺席由一次完整扫描的根索引证明，没有逐项远端探测——
            // 「文件操作之前」的取消点改为提交下一项之前的本地快照复核。
            var firstCommitted = false
            coEvery { port.resolveRemovalRef(next.id) } answers {
                if (!inFileOperation && firstCommitted) throw cancellation
                RefResolution.Ready(snapshot(next))
            }
            coEvery { port.removeConfirmedFiles(any()) } answers {
                if (firstArg<RemovalSnapshot>().ref.id == next.id) throw cancellation
                DeleteOutcome.Removed
            }
            coEvery { repository.deleteMediaRecord(row.id) } answers {
                firstCommitted = true
            }

            assertSame(cancellation, runCatching { engine.consumeAndExecute(key) }.exceptionOrNull())

            assertEquals(SyncRunOutcome.CANCELLED, checkNotNull(engine.runReceipts.value[1]).outcome)
            assertEquals(1, counts(key).done)
            assertEquals(1, engine.progress.value.completedFiles)
            assertEquals(if (inFileOperation) 1 else 0, counts(key).uncertain)
            assertEquals(if (inFileOperation) 0 else 1, counts(key).notStarted)
        }
        coVerify(exactly = 2) {
            logs.logAll(match { entries ->
                entries.any { it.action == "DELETE_LOCAL" && !it.dryRun && it.status == "SUCCESS" }
            })
        }
        coVerify(exactly = 2) { repository.deleteMediaRecord(row.id) }
        coVerify(exactly = 0) { repository.deleteMediaRecord(next.id) }
    }

    @Test
    fun mirrorRemovalWithoutDatabaseCommitRemainsUncertain() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(row.id) } throws IllegalStateException()

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(RunCounts(uncertain = 1, code = SyncErrorCode.DATABASE_ERROR), counts(key))
    }

    @Test
    fun replacementWithSamePathAfterConfirmationRequiresReview() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        val replacement = row.copy(id = row.id + 1)
        coEvery { repository.getByRelativePathAndRelationId(row.relativePath, 1) } returns replacement
        coEvery { port.resolveRemovalRef(row.id) } returns RefResolution.NoRow

        assertFalse(engine.consumeAndExecute(key).second)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        assertEquals(1, counts(key).notStarted)
        verifyNoDestructiveCalls()
    }

    @Test
    fun generationOrDatasetChangedDuringTailScanHoldsRemoval() = runTest(dispatcher) {
        val local = row.copy(volumeId = "external:volume", generation = "old", storageFormat = "CTR_V2", iv = ByteArray(8))
        for ((newRow, dataset) in listOf(local.copy(generation = "new") to "dataset", local to "new-dataset")) {
            stubMirror(local, "dataset")
            val key = queue(engine.dryRunReview(1))
            val tailEntered = CompletableDeferred<Unit>()
            val resumeTail = CompletableDeferred<Unit>()
            coEvery { client.listFiles("/") } coAnswers {
                tailEntered.complete(Unit)
                resumeTail.await()
                listOf(keptRemote)
            }
            val run = async { engine.consumeAndExecute(key) }
            tailEntered.await()
            coEvery { port.resolveRemovalRef(local.id) } returns RefResolution.Ready(snapshot(newRow, dataset))
            resumeTail.complete(Unit)

            assertFalse(run.await().second)
            assertEquals(1, counts(key).held)
        }
        verifyNoDestructiveCalls()
    }

    @Test
    fun remoteReturnAfterCompleteTailScanHoldsRemoval() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        // 尾扫时远端又出现了待删行：根索引精确命中 ⇒ 扣住，绝不删除
        coEvery { client.listFiles("/") } returns listOf(
            keptRemote, RemoteFile(row.relativePath, row.fileName, false, row.fileSize, 1000)
        )

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).held)
        // 干跑一次 + 尾扫一次，都是完整枚举（未配置扫描暂存时引擎直接走 listFiles）。
        coVerify(exactly = 2) { client.listFiles("/") }
        coVerify(exactly = 0) { client.probePresence(any()) }
        verifyNoDestructiveCalls()
    }

    @Test
    fun tailQuarantineFailurePreservesStructuredCodeAndHoldsRemoval() = runTest(dispatcher) {
        stubMirror()
        val key = queue(engine.dryRunReview(1))
        coEvery { client.listFiles("/") } throws RemoteScanQuarantineBlockedException()

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).held)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, counts(key).code)
        verifyNoDestructiveCalls()
    }

    @Test
    fun authenticationChangeAndMissingEvidenceRequireReview() = runTest(dispatcher) {
        stubMirror()
        val old = engine.dryRunReview(1)
        val changedCredentials = queue(old)
        revision = "new"
        assertFalse(engine.consumeAndExecute(changedCredentials).second)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        val missing = queue(engine.dryRunReview(1), confirmed = false)
        assertFalse(engine.consumeAndExecute(missing).second)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        verifyNoDestructiveCalls()
    }

    @Test
    fun queuedDownloadWithoutConfirmedVersionRequiresReview() = runTest(dispatcher) {
        val action = SyncAction(SyncActionType.DOWNLOAD, "next.mp4", 20, 1000)
        val key = queue(DryRunResult(listOf(action), emptyList()), confirmed = false)

        assertFalse(engine.consumeAndExecute(key).second)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        assertEquals(1, counts(key).notStarted)
        assertTrue(persisted.isEmpty())
        coVerify(exactly = 0) { client.connect(any(), any()); port.newAttempt(any(), any(), any()) }
    }

    @Test
    fun failedDownloadHoldsAllMirrorRemovals() = runTest(dispatcher) {
        stubMirror()
        coEvery { client.listFiles("/") } returns
            listOf(RemoteFile("download.mp4", "download.mp4", false, 20, 1000), keptRemote)
        coEvery { repository.getByRelativePathAndRelationId("download.mp4", 1) } returns null
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } returns false
        coEvery { client.connect(any(), any()) } returns Unit
        val review = engine.dryRunReview(1)
        assertEquals(1, review.toDownload.size)
        val key = queue(review)
        coEvery { client.connect(any(), any()) } throws SyncException(SyncErrorCode.ACCESS_DENIED, SyncOperation.CONNECT)

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).held)
        assertEquals(1, counts(key).failed)
        coVerify(exactly = 1) { client.listFiles("/") }
        verifyNoDestructiveCalls()
    }

    @Test
    fun failedTailScanKeepsCommittedDownloadAndHoldsTheOldCopy() = runTest(dispatcher) {
        stubMirror()
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        coEvery { client.listFiles("/") } returns listOf(remote, keptRemote)
        coEvery { repository.getByRelativePathAndRelationId("next.mp4", 1) } returns null
        coEvery { repository.upsert(any()) } returns 20L
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } returns false
        val attempt = SyncWriteAttempt(SyncStorageRef(20, "internal", plainSize = 20), "attempt")
        coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } returns attempt
        coEvery { port.openWriteSink(attempt) } answers { java.io.ByteArrayOutputStream() }
        coEvery { client.downloadConfirmedTo("next.mp4", RemoteDownloadVersion(20, 1000), any(), any()) } returns true
        coEvery { port.finalize(attempt) } returns true
        coEvery { port.verifyReadable(attempt) } returns Unit
        coEvery { port.updateSyncStorageMetadata(attempt, null, 20, 1000, any()) } returns 1
        val key = queue(engine.dryRunReview(1))
        coEvery { client.listFiles("/") } throws RemoteScanIncompleteException()

        assertFalse(engine.consumeAndExecute(key).second)
        assertEquals(1, counts(key).done)
        assertEquals(1, counts(key).held)
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, counts(key).code)
        coVerify(exactly = 1) { port.updateSyncStorageMetadata(attempt, null, 20, 1000, any()) }
        coVerify(exactly = 0) { port.deleteFinal(any()); repository.deleteById(any()) }
        verifyNoDestructiveCalls()
    }

    @Test
    fun confirmedNewDownloadKeepsItsTargetWhenDefaultChangesAfterVerification() = runTest(dispatcher) {
        val confirmedTarget = SyncVolumeTarget("external:volume")
        var defaultTarget = confirmedTarget
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        coEvery { repository.getBySyncRelationId(1) } returns emptyList()
        coEvery { client.listFiles("/") } returns listOf(remote)
        coEvery { repository.getByRelativePathAndRelationId(remote.path, 1) } returns null
        coEvery { port.snapshotDefaultVolume() } answers { defaultTarget }
        coEvery { port.ownedDatasetId() } returns "dataset"
        coEvery { port.usableSpace(confirmedTarget) } returns SyncSpaceOutcome.Unavailable(SyncErrorCode.STORAGE_UNAVAILABLE)
        coEvery { port.usableSpace(SyncVolumeTarget.INTERNAL) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } answers { firstArg<String>() == confirmedTarget.volumeId }
        val key = queue(engine.dryRunReview(1))
        coEvery { pending.markRunning(1) } answers { defaultTarget = SyncVolumeTarget.INTERNAL }

        assertFalse(engine.consumeAndExecute(key).second)

        assertEquals(SyncVolumeTarget.INTERNAL, defaultTarget)
        assertEquals(SyncErrorCode.STORAGE_UNAVAILABLE, counts(key).code)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        coVerify(exactly = 2) { port.snapshotDefaultVolume() }
        coVerify(exactly = 1) { port.usableSpace(confirmedTarget) }
        coVerify(exactly = 0) {
            port.usableSpace(SyncVolumeTarget.INTERNAL)
            repository.upsert(any())
            port.newAttempt(any(), SyncVolumeTarget.INTERNAL, any())
        }
    }

    @Test
    fun changeOfDefaultAfterVerificationRequiresReviewBeforeAnyWrite() = runTest(dispatcher) {
        val external = SyncVolumeTarget("external:volume")
        var default = external
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        coEvery { repository.getBySyncRelationId(1) } returns emptyList()
        coEvery { repository.getByRelativePathAndRelationId(remote.path, 1) } returns null
        coEvery { client.listFiles("/") } returns listOf(remote)
        coEvery { port.snapshotDefaultVolume() } answers { default }
        coEvery { port.ownedDatasetId() } returns "dataset"
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } answers { firstArg<String>() == external.volumeId }
        val key = queue(engine.dryRunReview(1))
        val verified = CompletableDeferred<Unit>()
        val startPipeline = CompletableDeferred<Unit>()
        coEvery { pending.markRunning(1) } coAnswers {
            verified.complete(Unit)
            startPipeline.await()
        }

        val result = async { engine.consumeAndExecute(key) }
        verified.await()
        withTimeout(1_000) {
            SyncConfigurationWrites.write { default = SyncVolumeTarget.INTERNAL }
        }
        startPipeline.complete(Unit)

        assertFalse(result.await().second)
        assertEquals(0, counts(key).done)
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, counts(key).code)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        coVerify(exactly = 0) {
            port.usableSpace(SyncVolumeTarget.INTERNAL)
            repository.upsert(any())
            port.newAttempt(any(), any(), any())
            port.openWriteSink(any())
        }
    }

    @Test
    fun relationSaveProceedsDuringDownloadAndChangedScopeHoldsMirrorRemoval() = runTest(dispatcher) {
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        var relation = checkNotNull(relations.getById(1))
        val relationDao = mockk<SyncRelationDao>()
        val writer = SyncRelationRepository(relationDao, mockk(), SyncConfigurationWrites)
        coEvery { relations.getById(1) } answers { relation }
        coEvery { relationDao.upsert(any()) } answers {
            val saved = firstArg<SyncRelationEntity>()
            if (saved.id == relation.id) relation = relation.copy(remotePath = saved.remotePath)
            saved.id
        }
        // Pass 1：下载传输期间保存无关关系不阻塞，且不影响当前下载提交。
        coEvery { repository.getBySyncRelationId(1) } returns emptyList()
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        val attempt = stubNewDownload(remote)
        // Pass 1 没有本地行：远端只列 next.mp4，否则 kept.mp4 也会成为待下载项。
        coEvery { client.listFiles("/") } returns listOf(remote)
        val downloadKey = queue(engine.dryRunReview(1))
        val downloadEntered = CompletableDeferred<Unit>()
        val resumeDownload = CompletableDeferred<Unit>()
        coEvery { client.downloadConfirmedTo(remote.path, RemoteDownloadVersion(20, 1000), any(), any()) } coAnswers {
            downloadEntered.complete(Unit)
            resumeDownload.await()
            true
        }
        val downloadRun = async { engine.consumeAndExecute(downloadKey) }
        downloadEntered.await()
        assertEquals(3L, withTimeout(1_000) { writer.save(relation.copy(id = 3, localBasePath = "other")) })
        resumeDownload.complete(Unit)
        assertTrue(downloadRun.await().second)
        assertEquals(RunCounts(done = 1), counts(downloadKey))

        // Pass 2（ADR-045 DELETE_LOCAL 前置）：镜像扫描期间修改当前关系路径不阻塞，扣住镜像清理并阻止后续下载写入。
        stubMirror()
        stubNewDownload(remote)
        val changedKey = queue(engine.dryRunReview(1))
        val scanEntered = CompletableDeferred<Unit>()
        val resumeScan = CompletableDeferred<Unit>()
        coEvery { client.listFiles("/") } coAnswers {
            scanEntered.complete(Unit)
            resumeScan.await()
            listOf(remote, keptRemote)
        }
        val changedRun = async { engine.consumeAndExecute(changedKey) }
        scanEntered.await()
        assertEquals(1L, withTimeout(1_000) { writer.save(relation.copy(remotePath = "/changed")) })
        resumeScan.complete(Unit)

        assertFalse(changedRun.await().second)
        assertEquals(RunCounts(held = 1, failed = 1, code = SyncErrorCode.SCAN_INCOMPLETE), counts(changedKey))
        coVerify(exactly = 1) { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) }
        coVerify(exactly = 1) { port.updateSyncStorageMetadata(attempt, null, 20, 1000, any()) }
        coVerify(exactly = 1) { client.downloadConfirmedTo(any(), any(), any(), any()) }
        verifyNoDestructiveCalls()
    }

    @Test
    fun sourceChangeDuringTransferDiscardsTmpAfterPriorMirrorRemoval() = runTest(dispatcher) {
        stubMirror()
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        val attempt = stubNewDownload(remote)
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit
        val key = queue(engine.dryRunReview(1))
        val downloadEntered = CompletableDeferred<Unit>()
        val resumeDownload = CompletableDeferred<Unit>()
        coEvery { client.downloadConfirmedTo(remote.path, RemoteDownloadVersion(20, 1000), any(), any()) } coAnswers {
            downloadEntered.complete(Unit)
            resumeDownload.await()
            true
        }
        coEvery { port.cancel(attempt) } returns Unit
        coEvery { repository.deleteById(20) } returns Unit

        val result = async { engine.consumeAndExecute(key) }
        downloadEntered.await()
        withTimeout(1_000) { SyncConfigurationWrites.write { revision = "updated" } }
        resumeDownload.complete(Unit)

        assertFalse(result.await().second)
        // ADR-045：DELETE_LOCAL 在下载前凭当时有效配置已完成，传输期源变更仅丢弃下载 tmp 与占位行。
        assertEquals(RunCounts(done = 1, failed = 1, code = SyncErrorCode.SCAN_INCOMPLETE), counts(key))
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, checkNotNull(engine.runReceipts.value[1]).outcome)
        coVerifyOrder {
            port.removeConfirmedFiles(match { it.matches(snapshot(row)) })
            repository.deleteMediaRecord(row.id)
            client.downloadConfirmedTo(remote.path, RemoteDownloadVersion(20, 1000), any(), any())
            port.cancel(attempt)
            repository.deleteById(20)
        }
        coVerify(exactly = 0) { port.finalize(any()); port.updateSyncStorageMetadata(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
    }

    private fun stubNewDownload(remote: RemoteFile): SyncWriteAttempt {
        coEvery { client.listFiles("/") } returns listOf(remote, keptRemote)
        coEvery { repository.getByRelativePathAndRelationId(remote.path, 1) } returns null
        coEvery { repository.upsert(any()) } returns 20L
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        every { port.isExternalVolume(any()) } returns false
        val attempt = SyncWriteAttempt(SyncStorageRef(20, "internal", plainSize = remote.size), "attempt")
        coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, remote.size) } returns attempt
        coEvery { port.openWriteSink(attempt) } answers { java.io.ByteArrayOutputStream() }
        coEvery { port.finalize(attempt) } returns true
        coEvery { port.verifyReadable(attempt) } returns Unit
        coEvery { port.updateSyncStorageMetadata(attempt, null, remote.size, remote.lastModified, any()) } returns 1
        return attempt
    }

    @Test
    fun staleStartAndStopLeaveNewPendingBatchIntact() = runTest(dispatcher) {
        stubMirror()
        val old = queue(engine.dryRunReview(1))
        engine.abandonPendingRun(old)
        val next = queue(engine.dryRunReview(1))
        val rows = persisted

        assertEquals(null, engine.consumeAndExecute(old).first)
        engine.abandonPendingRun(old, cancelled = true)

        assertEquals(rows, persisted)
        assertEquals(next, engine.activeRunKey(1))
        verifyNoDestructiveCalls()
    }

    @Test
    fun repeatedConfirmationAndCopiedActionCannotAuthorizeBothEnds() = runTest(dispatcher) {
        stubMirror()
        val trashed = PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        val local = row.copy(remoteModifiedTime = 1000)
        stubMirror(local)
        coEvery { repository.getByRelativePathAndRelationId(local.relativePath, 1) } returns local
        coEvery { playback.getTrashed() } returns listOf(trashed)
        coEvery { playback.getByVideoId(row.id) } returns trashed
        coEvery { client.listFiles("/") } returns listOf(
            keptRemote, RemoteFile(local.relativePath, local.fileName, false, local.fileSize, 1000)
        )
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(local.id) } returns Unit

        val review = engine.dryRunReview(1)
        val action = review.toDeleteBoth.single()
        val evidence = checkNotNull(review.evidence)
        assertTrue(runCatching { ConfirmedMirrorPlan(1, 1, evidence, listOf(action.copy())) }.isFailure)
        verifyNoDestructiveCalls()
        val plan = ConfirmedMirrorPlan(1, 1, evidence, listOf(action))
        val key1 = RunKey(1)
        val task1 = PendingSyncTask(1, "r", "", emptyList(), emptyList(), listOf(action)).also {
            it.runKey = key1
            it.confirmedPlan = plan
        }
        engine.setPendingTask(task1)
        assertTrue(engine.consumeAndExecute(key1).second)
        val key2 = RunKey(1)
        val task2 = PendingSyncTask(1, "r", "", emptyList(), emptyList(), listOf(action)).also {
            it.runKey = key2
            it.confirmedPlan = plan
        }
        engine.setPendingTask(task2)
        val (_, replaySuccess) = engine.consumeAndExecute(key2)
        assertFalse(replaySuccess)
        assertTrue(checkNotNull(engine.runReceipts.value[1]).reviewRequired)
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { repository.deleteMediaRecord(local.id) }
    }

    /**
     * Stage 11e / ADR-028：两端都已删除时断开失败只记日志：RunKey 统一执行照常返回 true。
     * 生产客户端的 `disconnect()` 自己吞掉 `Exception`，这里由桩直接抛出。
     */
    @Test
    fun confirmedDeleteKeepsItsResultWhenTheClientDisconnectsBadlyAfterBothEndsWereDeleted() = runTest(dispatcher) {
        stubMirror()
        val local = row.copy(remoteModifiedTime = 1000)
        stubMirror(local)
        coEvery { repository.getByRelativePathAndRelationId(local.relativePath, 1) } returns local
        val trashed = PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        coEvery { playback.getTrashed() } returns listOf(trashed)
        coEvery { playback.getByVideoId(row.id) } returns trashed
        coEvery { client.listFiles("/") } returns listOf(
            keptRemote, RemoteFile(local.relativePath, local.fileName, false, local.fileSize, 1000)
        )
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(local.id) } returns Unit
        val review = engine.dryRunReview(1)
        val action = review.toDeleteBoth.single()
        val plan = ConfirmedMirrorPlan(1, 1, checkNotNull(review.evidence), listOf(action))
        // 干跑自己的 finally 也会断开连接：桩必须在干跑之后安装。
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val key = RunKey(1)
        val task = PendingSyncTask(1, "r", "", emptyList(), emptyList(), listOf(action)).also {
            it.runKey = key
            it.confirmedPlan = plan
        }
        engine.setPendingTask(task)
        val (_, result) = engine.consumeAndExecute(key)

        assertTrue(result)
        assertEquals(SyncRunOutcome.SUCCESS, checkNotNull(engine.runReceipts.value[1]).outcome)
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { repository.deleteMediaRecord(local.id) }
    }
}

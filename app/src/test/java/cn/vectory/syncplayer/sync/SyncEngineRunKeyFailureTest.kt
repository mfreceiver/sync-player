package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * RunKey 运行在 [SyncEngine.consumeAndExecute] 的通用 `catch (e: Exception)` 里失败时，
 * pending_sync_action 行的终态：运行已终结（key 已出队、计划已消费），行必须随运行一起清掉，
 * 不能停留在 RUNNING / PENDING 等待一个永远不会到来的恢复入口。
 */
class SyncEngineRunKeyFailureTest {
    private val repository = mockk<VideoRepository>()
    private val playback = mockk<PlaybackRepository>()
    private val relations = mockk<SyncRelationRepository>(relaxed = true)
    private val sources = mockk<SyncSourceRepository>()
    private val logs = mockk<SyncLogRepository>(relaxed = true)
    private val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    private val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
    private val paths = StoragePaths(mockk(relaxed = true))
    private val context = mockk<Context>(relaxed = true)
    private val port = mockk<SyncStoragePort>()
    private val dispatcher = StandardTestDispatcher()
    private val pending = mockk<PendingSyncActionDao>(relaxed = true)
    private var persisted = emptyList<PendingSyncActionEntity>()
    private var nextRowId = 0L
    private val engine = SyncEngine(
        sources, relations, repository, playback, logs, mockk(), mockk(),
        pending, factory, paths, context, dispatcher, port,
    )

    @Before
    fun setUp() {
        // 合并扫描（阶段 2）每次 dry run 都读回收站集合；严格 mock 必须显式桩空。
        coEvery { playback.getTrashed() } returns emptyList()
        val relation = SyncRelation(id = 1, name = "r", syncSourceId = 2, remotePath = "/", localBasePath = "")
        val source = SyncSource(
            id = 2, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p"
        )
        coEvery { relations.getById(1) } returns relation
        coEvery { sources.getById(2) } returns source
        coEvery { sources.getByIdWithRevision(2) } coAnswers { source to "revision" }
        coEvery { pending.replaceForRelation(1, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { row -> row.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1) } coAnswers { persisted = emptyList() }
        coEvery { pending.getPendingByRelationId(1) } coAnswers { persisted.filter { row -> row.status == "PENDING" } }
        coEvery { pending.markRunning(1) } coAnswers { persisted = persisted.withStatus("PENDING", "RUNNING") }
        coEvery { pending.resetRunningToPending(1) } coAnswers {
            persisted = persisted.withStatus("RUNNING", "PENDING")
        }
        coEvery { pending.markCancelled(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "CANCELLED") }
        coEvery { pending.markCompleted(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "COMPLETED") }
        coEvery { pending.markFailed(1) } coAnswers { persisted = persisted.withStatus("RUNNING", "FAILED") }
    }

    @Test
    fun failureAfterMarkRunningClearsThePendingRows() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        val failure = SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD)
        coEvery { port.usableSpace(any()) } throws failure

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_IO_TRANSIENT), receipt.counts)
        coVerify(exactly = 1) { pending.markRunning(1) }
        coVerify(exactly = 1) { pending.markCancelled(1); pending.deleteByRelationId(1) }
        coVerify(exactly = 0) { pending.markCompleted(1); pending.markFailed(1); pending.resetRunningToPending(1) }
        coVerify(exactly = 0) { port.newAttempt(any(), any(), any()); repository.upsert(any()) }
    }

    @Test
    fun clearedRowsAreNotOfferedToTheRelationOnlyDrain() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        coEvery { port.usableSpace(any()) } throws
            SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD)
        runCatching { engine.consumeAndExecute(key) }

        // A leftover row would be reset to PENDING and re-offered without its RunKey / confirmed plan.
        assertNull(engine.consumePendingTask(1))
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 1) { pending.markRunning(1) }
    }

    @Test
    fun failureBeforeMarkRunningClearsThePendingRows() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        val failure = IllegalStateException("db read")
        coEvery { pending.getByRelationId(1) } throws failure

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(SyncRunOutcome.FAILED, checkNotNull(engine.runReceipts.value[1]).outcome)
        assertNull(engine.consumePendingTask(1))
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 0) { pending.markRunning(1) }
    }

    @Test
    fun failingCleanupKeepsTheOriginalFailureAndReceipt() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        val failure = SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.DOWNLOAD)
        coEvery { port.usableSpace(any()) } throws failure
        coEvery { pending.markCancelled(1) } throws IllegalStateException("db write")
        coEvery { pending.deleteByRelationId(1) } throws IllegalStateException("db write")

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(failure, thrown)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(SyncErrorCode.STORAGE_IO_TRANSIENT, receipt.counts.code)
    }

    @Test
    fun cancellationAtTheSamePointKeepsTheCancelledPath() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        val cancellation = CancellationException("stop")
        coEvery { port.usableSpace(any()) } throws cancellation

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(cancellation, thrown)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        assertEquals(SyncRunOutcome.CANCELLED, checkNotNull(engine.runReceipts.value[1]).outcome)
        coVerify(exactly = 1) { pending.markCancelled(1); pending.deleteByRelationId(1) }
        coVerify(exactly = 0) { pending.markCompleted(1); pending.markFailed(1) }
    }

    @Test
    fun runKeyTaskContainingDeleteBothWithoutPlanIsRejectedWithoutRunningOrDeletingRows() = runTest(dispatcher) {
        val (task, key) = queueOneDeleteBothPlan(attachPlan = false)

        val (returnedTask, success) = engine.consumeAndExecute(key)

        assertEquals(task, returnedTask)
        assertFalse(success)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertTrue(receipt.reviewRequired)
        assertEquals(RunCounts(notStarted = 2), receipt.counts)
        // 计划核验失败也必须结清已认领的行：先标失败再删除，残留会让下一轮重复执行同一批动作。
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 1) { pending.markFailed(1); pending.deleteByRelationId(1) }
        coVerify(exactly = 0) {
            pending.markRunning(1)
            pending.markCompleted(1)
            port.usableSpace(any())
            client.downloadTo(any(), any(), any())
            client.downloadConfirmedTo(any(), any(), any(), any())
            client.quarantineAndDelete(any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { client.connect(any(), any()) }
    }

    @Test
    fun emergencyReceiptAfterFailedPublishKeepsTheRejectionCode() = runTest(dispatcher) {
        val (_, key) = queueOneDeleteBothPlan()
        // markRunning 之后经 SyncConfigurationWrites 触发配置版本漂移，
        // 命中 executeDeleteBothPhase 内的复核拒绝（decidedCode = SCAN_INCOMPLETE）。
        val source = checkNotNull(sources.getById(2))
        coEvery { pending.markRunning(1) } coAnswers {
            persisted = persisted.withStatus("PENDING", "RUNNING")
            SyncConfigurationWrites.write {
                coEvery { sources.getByIdWithRevision(2) } returns (source to "revision-drifted")
            }
        }
        // 只有 Error 会逃出通用 catch(Exception)，走 exitAfterDeadRun 的紧急补发路径。
        val boom = AssertionError("receipt publish")
        var thrownOnce = false
        engine.runKeyExitProbe = { hit ->
            if (hit == SyncEngine.RunKeyExitPoint.RECEIPT_PUBLISHING && !thrownOnce) {
                thrownOnce = true
                throw boom
            }
        }

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(boom, thrown)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(key, receipt.key)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertTrue(receipt.reviewRequired)
        // 拒绝原因不能在补发路径上退化成「无错误码」，否则 UI 只能提示笼统失败。
        assertEquals(RunCounts(notStarted = 2, code = SyncErrorCode.SCAN_INCOMPLETE), receipt.counts)
        coVerify(exactly = 0) {
            client.quarantineAndDelete(any(), any(), any(), any(), any())
            client.downloadConfirmedTo(any(), any(), any(), any())
        }
    }

    /** Queues a plan holding one download and one `DELETE_BOTH`. */
    private suspend fun queueOneDeleteBothPlan(attachPlan: Boolean = true): Pair<PendingSyncTask, RunKey> {
        val trashedRow = VideoItemEntity(
            id = 7L, syncRelationId = 1L, relativePath = "trashed.mp4",
            fileName = "trashed.mp4", fileSize = 10L, remoteModifiedTime = 1000L,
        )
        val snapshot = (classifyRemovalRef(trashedRow, null) as RefResolution.Ready).snapshot
        coEvery { repository.getBySyncRelationId(1) } returns listOf(trashedRow)
        coEvery { repository.getByRelativePathAndRelationId("trashed.mp4", 1) } returns trashedRow
        coEvery { repository.getByRelativePathAndRelationId("next.mp4", 1) } returns null
        coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))
        coEvery { playback.getByVideoId(7L) } returns PlaybackRecordEntity(videoItemId = 7L, isTrashed = true)
        coEvery { client.listFiles("/") } returns listOf(
            RemoteFile("trashed.mp4", "trashed.mp4", false, 10L, 1000L),
            RemoteFile("next.mp4", "next.mp4", false, 20L, 2000L),
        )
        coEvery { port.probeFinalized(7L, 10L) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(7L) } returns RefResolution.Ready(snapshot)
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns "dataset"
        every { port.isVolumeAvailable(any()) } returns true

        val review = engine.dryRunReview(1)
        assertEquals(1, review.toDownload.size)
        assertEquals(1, review.toDeleteBoth.size)
        val key = RunKey(1)
        val task = PendingSyncTask(1, "r", "", review.toDownload, review.toDelete, review.toDeleteBoth)
        task.runKey = key
        if (attachPlan) {
            task.confirmedPlan = ConfirmedMirrorPlan(
                1, 1, checkNotNull(review.evidence), review.toDownload + review.toDelete + review.toDeleteBoth
            )
        }
        engine.setPendingTask(task)
        return task to key
    }

    private fun List<PendingSyncActionEntity>.withStatus(from: String, to: String) =
        map { row -> if (row.status == from) row.copy(status = to) else row }

    /** Queues a confirmed plan holding exactly one download, built by a real dry run. */
    private suspend fun queueOneDownloadPlan(): RunKey {
        val remote = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
        coEvery { repository.getBySyncRelationId(1) } returns emptyList()
        coEvery { client.listFiles("/") } returns listOf(remote)
        coEvery { repository.getByRelativePathAndRelationId(remote.path, 1) } returns null
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns "dataset"
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        val review = engine.dryRunReview(1)
        val task = PendingSyncTask(1, "r", "", review.toDownload, review.toDelete)
        val key = RunKey(1)
        task.runKey = key
        task.confirmedPlan = ConfirmedMirrorPlan(
            1, 1, checkNotNull(review.evidence), review.toDownload + review.toDelete
        )
        engine.setPendingTask(task)
        assertEquals(listOf("PENDING"), persisted.map { it.status })
        return key
    }
}

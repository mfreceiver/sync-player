package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * 阶段 2 复审回归：
 *  - P1-2：按预览实例撤权（dryRun 失败清旧预览、重扫失效旧证据、abandonPendingRun 仅撤本实例保留其他关系与新预览）；
 *  - P2-1 #3：混合 ConfirmedMirrorPlan 拆分断言（DELETE_BOTH / DELETE_LOCAL 无交叉）；
 *  - P2-1 #4：确认后恢复出回收站 → verifyPlan 拒绝、执行器零调用。
 */
class SyncEnginePreviewAuthorizationTest {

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
    private val pending = mockk<PendingSyncActionDao>(relaxed = true)
    private val dispatcher = StandardTestDispatcher()
    private val persisted = mutableMapOf<Long, List<PendingSyncActionEntity>>()
    private var nextRowId = 1L

    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p",
    )
    private val relation1 = SyncRelation(
        id = 1L, name = "r1", syncSourceId = 10L, remotePath = "/r1", localBasePath = "videos",
    )
    private val relation2 = SyncRelation(
        id = 2L, name = "r2", syncSourceId = 10L, remotePath = "/r2", localBasePath = "clips",
    )

    private lateinit var engine: SyncEngine

    @Before
    fun setUp() {
        persisted.clear()
        nextRowId = 1L
        coEvery { relations.getById(1L) } returns relation1
        coEvery { relations.getById(2L) } returns relation2
        coEvery { sources.getById(10L) } returns source
        coEvery { sources.getByIdWithRevision(10L) } returns (source to "rev-1")
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns null
        every { port.isVolumeAvailable(any()) } returns true
        coEvery { pending.replaceForRelation(any(), any()) } coAnswers {
            val rid = firstArg<Long>()
            persisted[rid] = secondArg<List<PendingSyncActionEntity>>().map { row -> row.copy(id = nextRowId++) }
        }
        coEvery { pending.getByRelationId(any()) } coAnswers { persisted[firstArg()].orEmpty() }
        coEvery { pending.deleteByRelationId(any()) } coAnswers { persisted.remove(firstArg()) }
        coEvery { pending.markRunning(any()) } coAnswers {
            val rid = firstArg<Long>()
            persisted[rid] = persisted[rid].orEmpty().map { r ->
                if (r.status == "PENDING") r.copy(status = "RUNNING") else r
            }
        }
        coEvery { pending.markCompleted(any()) } coAnswers {
            val rid = firstArg<Long>()
            persisted[rid] = persisted[rid].orEmpty().map { r ->
                if (r.status == "RUNNING") r.copy(status = "COMPLETED") else r
            }
        }
        coEvery { pending.markFailed(any()) } coAnswers {
            val rid = firstArg<Long>()
            persisted[rid] = persisted[rid].orEmpty().map { r ->
                if (r.status == "RUNNING") r.copy(status = "FAILED") else r
            }
        }
        coEvery { pending.markCancelled(any()) } coAnswers {
            val rid = firstArg<Long>()
            persisted[rid] = persisted[rid].orEmpty().map { r ->
                if (r.status == "RUNNING") r.copy(status = "CANCELLED") else r
            }
        }
        engine = SyncEngine(
            sources, relations, repository, playback, logs,
            mockk(), mockk(), pending, factory, paths, context, dispatcher, port,
        )
    }

    private suspend fun executeDeleteBoth(
        relationId: Long,
        actions: List<SyncAction>,
        plan: ConfirmedMirrorPlan?,
    ): SyncRunReceipt {
        val rel = if (relationId == 1L) relation1 else relation2
        val key = RunKey(relationId)
        val task = PendingSyncTask(relationId, rel.name, rel.localBasePath, emptyList(), emptyList(), actions)
        task.runKey = key
        task.confirmedPlan = plan
        engine.setPendingTask(task)
        engine.consumeAndExecute(key)
        return checkNotNull(engine.runReceipts.value[relationId])
    }

    private fun localRow(id: Long, relationId: Long, relPath: String, size: Long = 10L, mtime: Long = 5_000L) =
        VideoItemEntity(
            id = id,
            syncRelationId = relationId,
            relativePath = relPath,
            fileName = relPath.substringAfterLast('/'),
            fileSize = size,
            remoteModifiedTime = mtime,
        )

    private fun stubTrashedCandidate(row: VideoItemEntity, remotePath: String, remoteName: String) {
        val snapshot = (classifyRemovalRef(row, null) as RefResolution.Ready).snapshot
        val trashed = PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        coEvery { repository.getBySyncRelationId(row.syncRelationId!!) } returns listOf(row)
        coEvery { repository.getByRelativePathAndRelationId(row.relativePath, row.syncRelationId!!) } returns row
        coEvery { playback.getByVideoId(row.id) } returns trashed
        coEvery { port.probeFinalized(row.id, row.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(row.id) } returns RefResolution.Ready(snapshot)
        coEvery { client.listFiles(remotePath) } returns listOf(
            RemoteFile(remoteName, remoteName, false, row.fileSize, row.remoteModifiedTime ?: 0L),
        )
    }

    private fun stubDeleteSuccess(row: VideoItemEntity) {
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit
    }

    private fun verifyZeroDestructiveCalls() {
        coVerify(exactly = 0) {
            client.quarantineAndDelete(any(), any(), any(), any(), any())
            port.removeConfirmedFiles(any())
            port.removeLocalFiles(any(), any())
            repository.deleteMediaRecord(any())
        }
    }

    @Test
    fun `dryRunReview followed by failed dryRun revokes old preview so RunKey delete is rejected`() =
        runTest(dispatcher) {
            val row = localRow(id = 7L, relationId = 1L, relPath = "videos/a.mp4")
            stubTrashedCandidate(row, "/r1", "a.mp4")
            coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))

            val first = engine.dryRunReview(1L)
            assertNull(first.error)
            assertEquals(1, first.toDeleteBoth.size)
            val stalePlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(first.evidence), first.toDeleteBoth)

            coEvery { client.listFiles("/r1") } throws IOException("scan-failed")
            val failedDryRun = engine.dryRun(1L)
            assertEquals(SyncErrorCode.SCAN_INCOMPLETE, failedDryRun.error?.code)

            val receipt = executeDeleteBoth(1L, first.toDeleteBoth, stalePlan)
            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertTrue(receipt.reviewRequired)
            verifyZeroDestructiveCalls()
            coVerify(exactly = 2) { client.connect(any(), any()) }
        }

    @Test
    fun `rescanning the same relation invalidates previous preview evidence`() = runTest(dispatcher) {
        val row = localRow(id = 7L, relationId = 1L, relPath = "videos/a.mp4")
        stubTrashedCandidate(row, "/r1", "a.mp4")
        stubDeleteSuccess(row)
        coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))

        val first = engine.dryRunReview(1L)
        val oldAction = first.toDeleteBoth.single()
        val oldPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(first.evidence), listOf(oldAction))

        val second = engine.dryRunReview(1L)
        val newAction = second.toDeleteBoth.single()
        val newPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(second.evidence), listOf(newAction))

        val staleWithPlan = executeDeleteBoth(1L, listOf(oldAction), oldPlan)
        val staleWithoutPlan = executeDeleteBoth(1L, listOf(oldAction), null)

        assertEquals(SyncRunOutcome.FAILED, staleWithPlan.outcome)
        assertTrue(staleWithPlan.reviewRequired)
        assertEquals(SyncRunOutcome.FAILED, staleWithoutPlan.outcome)
        assertTrue(staleWithoutPlan.reviewRequired)
        verifyZeroDestructiveCalls()

        val freshReceipt = executeDeleteBoth(1L, listOf(newAction), newPlan)
        assertEquals(SyncRunOutcome.SUCCESS, freshReceipt.outcome)
        coVerify(exactly = 1) { client.quarantineAndDelete("a.mp4", any(), any(), any(), any()) }
    }

    @Test
    fun `abandonPendingRun revokes its preview authorization without affecting other relations`() =
        runTest(dispatcher) {
            val row1 = localRow(id = 7L, relationId = 1L, relPath = "videos/a.mp4")
            val row2 = localRow(id = 8L, relationId = 2L, relPath = "clips/b.mp4")
            stubTrashedCandidate(row1, "/r1", "a.mp4")
            stubTrashedCandidate(row2, "/r2", "b.mp4")
            coEvery { client.listFiles("/r1") } returns listOf(
                RemoteFile("a.mp4", "a.mp4", false, 10L, 5_000L),
                RemoteFile("dl.mp4", "dl.mp4", false, 20L, 6_000L),
            )
            coEvery { playback.getTrashed() } returns listOf(
                PlaybackRecordEntity(videoItemId = 7L, isTrashed = true),
                PlaybackRecordEntity(videoItemId = 8L, isTrashed = true),
            )
            stubDeleteSuccess(row2)

            val review1 = engine.dryRunReview(1L)
            val review2 = engine.dryRunReview(2L)
            val plan1 = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review1.evidence), review1.toDeleteBoth)
            val plan2 = ConfirmedMirrorPlan(2L, 1L, checkNotNull(review2.evidence), review2.toDeleteBoth)
            val key1 = RunKey(1L)
            val task1 = PendingSyncTask(1L, "r1", "videos", review1.toDownload, emptyList())
            task1.runKey = key1
            task1.confirmedPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review1.evidence), review1.toDownload)
            engine.setPendingTask(task1)

            engine.abandonPendingRun(key1)

            val revoked = executeDeleteBoth(1L, review1.toDeleteBoth, plan1)
            assertEquals(SyncRunOutcome.FAILED, revoked.outcome)
            assertTrue(revoked.reviewRequired)
            verifyZeroDestructiveCalls()

            val receipt2 = executeDeleteBoth(2L, review2.toDeleteBoth, plan2)
            assertEquals(SyncRunOutcome.SUCCESS, receipt2.outcome)
            coVerify(exactly = 1) { client.quarantineAndDelete("b.mp4", any(), any(), any(), any()) }
        }

    @Test
    fun `abandonPendingRun preserves a newer preview on the same relation`() = runTest(dispatcher) {
        val row1 = localRow(id = 7L, relationId = 1L, relPath = "videos/a.mp4")
        stubTrashedCandidate(row1, "/r1", "a.mp4")
        coEvery { client.listFiles("/r1") } returns listOf(
            RemoteFile("a.mp4", "a.mp4", false, 10L, 5_000L),
            RemoteFile("dl.mp4", "dl.mp4", false, 20L, 6_000L),
        )
        coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))
        stubDeleteSuccess(row1)

        val first = engine.dryRunReview(1L)
        val key1 = RunKey(1L)
        val task1 = PendingSyncTask(1L, "r1", "videos", first.toDownload, emptyList())
        task1.runKey = key1
        task1.confirmedPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(first.evidence), first.toDownload)
        engine.setPendingTask(task1)

        coEvery { client.listFiles("/r1") } returns listOf(
            RemoteFile("a.mp4", "a.mp4", false, 10L, 5_000L),
        )
        val newer = engine.dryRunReview(1L)
        val newerPlan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(newer.evidence), newer.toDeleteBoth)
        engine.abandonPendingRun(key1)

        val receipt = executeDeleteBoth(1L, newer.toDeleteBoth, newerPlan)
        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        coVerify(exactly = 1) { client.quarantineAndDelete("a.mp4", any(), any(), any(), any()) }
    }

    @Test
    fun `mixed ConfirmedMirrorPlan splits DELETE_BOTH and DELETE_LOCAL cleanly`() = runTest(dispatcher) {
        val rowA = localRow(id = 7L, relationId = 1L, relPath = "videos/A.mp4", size = 10L, mtime = 5_000L)
        val rowB = localRow(id = 8L, relationId = 1L, relPath = "videos/B.mp4", size = 20L, mtime = 6_000L)
        val snapA = (classifyRemovalRef(rowA, null) as RefResolution.Ready).snapshot
        val snapB = (classifyRemovalRef(rowB, null) as RefResolution.Ready).snapshot
        coEvery { repository.getBySyncRelationId(1L) } returns listOf(rowA, rowB)
        coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))
        coEvery { port.probeFinalized(7L, 10L) } returns MediaProbeState.VALID
        coEvery { port.probeFinalized(8L, 20L) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(7L) } returns RefResolution.Ready(snapA)
        coEvery { port.resolveRemovalRef(8L) } returns RefResolution.Ready(snapB)
        coEvery { client.listFiles("/r1") } returns listOf(
            RemoteFile("A.mp4", "A.mp4", false, 10L, 5_000L),
            RemoteFile("C.mp4", "C.mp4", false, 30L, 7_000L),
        )

        val review = engine.dryRunReview(1L)
        val allActions = review.toDownload + review.toDelete + review.toDeleteBoth
        val plan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review.evidence), allActions)
        val subset = allActions.dropLast(1)
        val partial = ConfirmedMirrorPlan(2L, 1L, checkNotNull(review.evidence), subset)
        assertFalse(partial.consume(subset))

        assertEquals(setOf("videos/A.mp4"), plan.bothEndsRemovals.keys)
        assertEquals(setOf("videos/B.mp4"), plan.localMirrorRemovals.keys)
        assertEquals(setOf<SyncAction>(review.toDeleteBoth.single()), plan.deleteAuthorizationsMap().keys)
        val deleteOnly = review.toDeleteBoth
        val rejected = ConfirmedMirrorPlan(3L, 1L, checkNotNull(review.evidence), deleteOnly)
        val receipt = executeDeleteBoth(1L, deleteOnly, rejected)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertTrue(receipt.reviewRequired)
        verifyZeroDestructiveCalls()
    }

    @Test
    fun `restoring trashed item after confirmation makes verifyPlan reject with zero deletions`() =
        runTest(dispatcher) {
            val row = localRow(id = 7L, relationId = 1L, relPath = "videos/a.mp4")
            stubTrashedCandidate(row, "/r1", "a.mp4")
            coEvery { playback.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))

            val review = engine.dryRunReview(1L)
            val action = review.toDeleteBoth.single()
            val plan = ConfirmedMirrorPlan(1L, 1L, checkNotNull(review.evidence), listOf(action))

            // 确认后用户把文件从回收站恢复：isTrashed = false
            coEvery { playback.getByVideoId(7L) } returns PlaybackRecordEntity(videoItemId = 7L, isTrashed = false)

            val receipt = executeDeleteBoth(1L, listOf(action), plan)

            assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
            assertTrue(receipt.reviewRequired)
            verifyZeroDestructiveCalls()
            coVerify(exactly = 1) { client.connect(any(), any()) }
        }
}

package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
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
import java.io.IOException

/**
 * Stage 11c / ADR-025（端到端回执，harness 同 [SyncEngineRunKeyFailureTest]）：
 * RunKey 运行在管线 run 级 catch-all 里失败后，失败处理分支的簿记写入（`lastSync` 快照、`SYNC` 失败
 * 历史行）再抛异常时，回执仍携带真实错误码——不被 [SyncEngine.consumeAndExecute] 通用分支的
 * `UNKNOWN` 遮蔽，异常也不再逃出 `consumeAndExecute`。
 *
 * 两条均为红用例（修复前：簿记异常逃出管线，`consumeAndExecute` 抛出 IOException，回执码为 UNKNOWN）。
 *
 * Stage 11d / ADR-027（pending 行结清）：运行结果定下之后 `finalize` 清行失败时，回执与返回值保持
 * 已定的结果，异常不逃出 RunKey 路径与 relation-only drain；`finalize` 自身抛出的 CancellationException
 * 仍走取消分支（CE-first，pin）。
 */
class SyncEngineFailureBookkeepingTest {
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
    private val mirrorRow =
        VideoItemEntity(id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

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
        coEvery { repository.getByRelativePathAndRelationId(mirrorRow.relativePath, 1) } returns mirrorRow
    }

    @Test
    fun `receipt keeps the carried code when the failure snapshot write throws`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        // run 级 catch-all 的入口：卷判定位于 run 级 try 内、任何文件动作之前。
        every { port.isExternalVolume(any()) } throws
            SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD)
        coEvery { relations.updateLastSync(any(), any()) } throws IOException("db")

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertNull("bookkeeping failure must not escape the engine", thrown)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR), receipt.counts)
        coVerify(exactly = 0) { port.newAttempt(any(), any(), any()); repository.upsert(any()) }
    }

    @Test
    fun `receipt keeps the carried code when the failure history line throws`() = runTest(dispatcher) {
        val key = queueOneDownloadPlan()
        every { port.isExternalVolume(any()) } throws
            SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD)
        coEvery { logs.log("SYNC", "", "FAILED", false, null, any()) } throws IOException("db")

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertNull("bookkeeping failure must not escape the engine", thrown)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(RunCounts(notStarted = 1, code = SyncErrorCode.STORAGE_ERROR), receipt.counts)
        coVerify(exactly = 1) {
            relations.updateLastSync(1, SyncOutcome(SyncOutcome.Status.FAILED, "STORAGE_ERROR"))
        }
    }

    // ---- Stage 11d / ADR-027：运行结果定下之后的 pending 行结清 ----

    @Test
    fun `all-success run keeps its receipt when the pending row finalize throws`() = runTest(dispatcher) {
        DebugLogger.clear()
        val key = queueMirrorRemoval()
        coEvery { pending.markCompleted(1) } throws IOException("db")

        val result = runCatching { engine.consumeAndExecute(key) }

        assertNull("pending-row bookkeeping failure must not escape the engine", result.exceptionOrNull())
        val (task, success) = result.getOrThrow()
        assertEquals(1L, task?.relationId)
        assertTrue(success)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        assertEquals(RunCounts(done = 1), receipt.counts)
        // 结清失败后的兜底：行照常清掉（不复位为 PENDING）。
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 1) { pending.markCancelled(1); pending.deleteByRelationId(1) }
        val logs = DebugLogger.snapshot().filter { it.message.startsWith("pending-row finalize failed") }
        assertEquals(1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains("IOException"))
        assertFalse(logs.single().message.contains("db"))
    }

    @Test
    fun `review outcome keeps its receipt when the pending row finalize throws`() = runTest(dispatcher) {
        val review = DryRunResult(listOf(SyncAction(SyncActionType.DOWNLOAD, "next.mp4", 20, 1000)), emptyList())
        val key = queue(review, confirmed = false)
        coEvery { pending.markFailed(1) } throws IOException("db")

        val result = runCatching { engine.consumeAndExecute(key) }

        assertNull("pending-row bookkeeping failure must not escape the engine", result.exceptionOrNull())
        val (task, success) = result.getOrThrow()
        assertEquals(1L, task?.relationId)
        assertFalse(success)
        val receipt = checkNotNull(engine.runReceipts.value[1])
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertTrue(receipt.reviewRequired)
        assertEquals(RunCounts(notStarted = 1), receipt.counts)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 1) { pending.markCancelled(1); pending.deleteByRelationId(1) }
    }

    @Test
    fun `cancellation raised by the pending row finalize keeps the cancelled path`() = runTest(dispatcher) {
        val key = queueMirrorRemoval()
        val cancellation = CancellationException("stop")
        coEvery { pending.markCompleted(1) } throws cancellation

        val thrown = runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

        assertSame(cancellation, thrown)
        assertEquals(SyncRunOutcome.CANCELLED, checkNotNull(engine.runReceipts.value[1]).outcome)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
        coVerify(exactly = 1) { pending.markCancelled(1); pending.deleteByRelationId(1) }
    }

    @Test
    fun `relation-only drain survives a failing pending row finalize`() = runTest(dispatcher) {
        val task = stageRelationOnlyDownload()
        stubLegacyRunFailure()
        coEvery { pending.markFailed(1) } throws IOException("db")

        val result = runCatching { engine.consumeAndExecute(1L) }

        assertNull("pending-row bookkeeping failure must not escape the drain", result.exceptionOrNull())
        val (last, success) = result.getOrThrow()
        // The engine drains a decoded copy of the queued task: compare by value.
        assertEquals(task, last)
        assertFalse(success)
        assertEquals(emptyList<PendingSyncActionEntity>(), persisted)
    }

    @Test
    fun `relation-only drain stops instead of re-running when the rows cannot be cleared`() = runTest(dispatcher) {
        stageRelationOnlyDownload()
        stubLegacyRunFailure()
        coEvery { pending.markFailed(1) } throws IOException("db")
        coEvery { pending.markCancelled(1) } throws IOException("db")
        coEvery { pending.deleteByRelationId(1) } throws IOException("db")

        val result = runCatching { engine.consumeAndExecute(1L) }

        assertNull("pending-row bookkeeping failure must not escape the drain", result.exceptionOrNull())
        val (last, success) = result.getOrThrow()
        assertEquals(1L, last?.relationId)
        assertFalse(success)
        // 行清不掉：drain 停在这一轮，不把同一个动作重新执行。
        coVerify(exactly = 1) { pending.markRunning(1) }
    }

    // ---- Stage 11f / ADR-029：镜像清理收尾的断开异常不替换已定结果

    @Test
    fun `all-success run keeps its receipt when the client disconnect throws during the mirror removal tail`() =
        runTest(dispatcher) {
            DebugLogger.clear()
            val key = queueMirrorRemoval()
            // 干跑自己的 finally 也会断开连接：桩必须在干跑之后安装。
            coEvery { client.disconnect() } throws IllegalStateException("transport")

            val result = runCatching { engine.consumeAndExecute(key) }

            assertNull(result.exceptionOrNull())
            val (task, success) = result.getOrThrow()
            assertEquals(1L, task?.relationId)
            assertTrue(success)
            val receipt = checkNotNull(engine.runReceipts.value[1])
            // 修复前：removeMirrorCopies 的 catch-all 把断开异常折成 UNKNOWN
            assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
            assertEquals(RunCounts(done = 1), receipt.counts)
            val logs = DebugLogger.snapshot().filter { it.message.startsWith("MIRROR_REMOVAL disconnect") }
            assertEquals(logs.toString(), 1, logs.size)
            assertEquals(DebugLogger.Level.WARN, logs.single().level)
            assertTrue(logs.single().message.contains("IllegalStateException"))
            assertFalse(logs.single().message.contains("transport"))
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
        return queue(engine.dryRunReview(1))
    }

    /** Queues a confirmed plan holding exactly one mirror removal that succeeds end to end. */
    private suspend fun queueMirrorRemoval(): RunKey {
        coEvery { repository.getBySyncRelationId(1) } returns listOf(mirrorRow, keptLocal)
        coEvery { port.probeFinalized(mirrorRow.id, mirrorRow.fileSize) } returns MediaProbeState.VALID
        coEvery { port.probeFinalized(keptLocal.id, keptLocal.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(mirrorRow.id) } returns
            RefResolution.Ready((classifyRemovalRef(mirrorRow, null) as RefResolution.Ready).snapshot)
        every { port.isVolumeAvailable(mirrorRow.volumeId) } returns true
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        // ADR-052：远端仍有一个已同步的媒体（根索引非空），镜像行才可被证明缺席。
        coEvery { client.listFiles("/") } returns listOf(keptRemote)
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(mirrorRow.id) } returns Unit
        return queue(engine.dryRunReview(1))
    }

    private suspend fun queue(review: DryRunResult, confirmed: Boolean = true): RunKey {
        val key = RunKey(1)
        val task = PendingSyncTask(1, "r", "", review.toDownload, review.toDelete)
        task.runKey = key
        if (confirmed) {
            task.confirmedPlan = ConfirmedMirrorPlan(
                1, 1, checkNotNull(review.evidence), review.toDownload + review.toDelete
            )
        }
        engine.setPendingTask(task)
        assertEquals(listOf("PENDING"), persisted.map { it.status })
        return key
    }

    /** A relation-only task (no RunKey): nothing is queued, the legacy drain picks the rows up. */
    private suspend fun stageRelationOnlyDownload(): PendingSyncTask {
        val task = PendingSyncTask(
            1, "r", "", listOf(SyncAction(SyncActionType.DOWNLOAD, "next.mp4", 20, 1000)), emptyList()
        )
        engine.setPendingTask(task)
        assertEquals(listOf("PENDING"), persisted.map { it.status })
        return task
    }

    /** The legacy run stops at the space preflight (volume unavailable) and returns false without throwing. */
    private fun stubLegacyRunFailure() {
        coEvery { repository.getByRelativePathAndRelationId("next.mp4", 1) } returns null
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Unavailable(SyncErrorCode.STORAGE_UNAVAILABLE)
    }
}

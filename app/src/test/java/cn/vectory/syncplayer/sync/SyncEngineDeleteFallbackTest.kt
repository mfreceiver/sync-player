package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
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
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Sol 第 10 轮：删除执行器的兜底分支经 Engine 的确认删除入口交回什么。
 *
 * Engine 在确认删除这条路没有兜底 catch（见 [SyncRemovalIntentTest]）：健康兜底交回 FAILED + UNKNOWN 的回执；
 * 兜底自身在中途失败时转交优先异常（原始 `Error`，其后才是兜底与断开各自抛出的异常），已发布的终态相位保持 FAILED。
 * 夹具同 [SyncRemovalIntentTest]（那边的夹具是私有的，且那个类已贴近 detekt `LargeClass` 上限）。
 */
class SyncEngineDeleteFallbackTest {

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
    private val row =
        VideoItemEntity(id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

    @Before
    fun setUp() {
        persisted = emptyList()
        nextRowId = 0L
        val relation = SyncRelation(id = 1, name = "r", syncSourceId = 2, remotePath = "/", localBasePath = "")
        val source = SyncSource(
            id = 2, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p"
        )
        coEvery { relations.getById(1) } returns relation
        coEvery { sources.getById(2) } returns source
        coEvery { sources.getByIdWithRevision(2) } coAnswers { source to "revision" }
        coEvery { pending.replaceForRelation(1, any()) } coAnswers {
            persisted = secondArg<List<PendingSyncActionEntity>>().map { r -> r.copy(id = ++nextRowId) }
        }
        coEvery { pending.getByRelationId(1) } coAnswers { persisted }
        coEvery { pending.deleteByRelationId(1) } coAnswers { persisted = emptyList() }
        coEvery { pending.markRunning(1) } coAnswers {
            persisted = persisted.map { r -> if (r.status == "PENDING") r.copy(status = "RUNNING") else r }
        }
        coEvery { pending.markCompleted(1) } coAnswers {
            persisted = persisted.map { r -> if (r.status == "RUNNING") r.copy(status = "COMPLETED") else r }
        }
        coEvery { pending.markFailed(1) } coAnswers {
            persisted = persisted.map { r -> if (r.status == "RUNNING") r.copy(status = "FAILED") else r }
        }
        coEvery { pending.markCancelled(1) } coAnswers {
            persisted = persisted.map { r -> if (r.status == "RUNNING") r.copy(status = "CANCELLED") else r }
        }
    }

    private suspend fun executeConfirmedDeleteViaRunKey(
        action: SyncAction,
        plan: ConfirmedMirrorPlan,
    ): SyncRunReceipt {
        val key = RunKey(1)
        val task = PendingSyncTask(1, "r", "", emptyList(), emptyList(), listOf(action))
        task.runKey = key
        task.confirmedPlan = plan
        engine.setPendingTask(task)
        engine.consumeAndExecute(key)
        return checkNotNull(engine.runReceipts.value[1])
    }

    private fun snapshot(local: VideoItemEntity): RemovalSnapshot =
        (classifyRemovalRef(local, null) as RefResolution.Ready).snapshot

    /** 确认删除入口：干跑出动作与证据，构造一次性 plan。干跑自己的 finally 也会断开连接。 */
    private suspend fun confirmedPlan(): Pair<SyncAction, ConfirmedMirrorPlan> {
        val local = row.copy(remoteModifiedTime = 1000)
        coEvery { repository.getBySyncRelationId(1) } returns listOf(local)
        coEvery { port.probeFinalized(local.id, local.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(local.id) } returns RefResolution.Ready(snapshot(local))
        every { port.isVolumeAvailable(local.volumeId) } returns true
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { client.listFiles("/") } returns
            listOf(RemoteFile(local.relativePath, local.fileName, false, local.fileSize, 1000))
        coEvery { client.probePresence(local.relativePath) } returns RemotePresence.ProvenAbsent
        coEvery { repository.getByRelativePathAndRelationId(local.relativePath, 1) } returns local
        val trashedRecord = PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        coEvery { playback.getTrashed() } returns listOf(trashedRecord)
        coEvery { playback.getByVideoId(row.id) } returns trashedRecord
        val review = engine.dryRunReview(1)
        val action = review.toDeleteBoth.single()
        return action to ConfirmedMirrorPlan(1, 1, checkNotNull(review.evidence), listOf(action))
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    /** 原始对象（协程栈恢复可能给出带 cause 的副本）的 suppressed，逐个同样取原始对象。 */
    private fun suppressedOf(thrown: Throwable): List<Throwable> = unwrap(thrown).suppressed.map { unwrap(it) }

    private suspend fun escapeOf(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: Throwable) {
        e
    }

    @Test
    fun `a healthy fallback hands the engine a FAILED receipt with UNKNOWN counts`() = runTest(dispatcher) {
        val (action, plan) = confirmedPlan()
        // 干跑自己的 finally 也会断开连接：桩必须在干跑之后安装。
        coEvery { client.connect(any(), any()) } throws LinkageError("boom")
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { relations.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }

        val receipt = executeConfirmedDeleteViaRunKey(action, plan)

        val counts = RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN)
        assertEquals(SyncRunOutcome.FAILED, receipt.outcome)
        assertEquals(counts, receipt.counts)
        assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        assertFalse(engine.progress.value.isRunning)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, SyncErrorCode.UNKNOWN.name)), attempts)
        // 干跑的 finally 与执行器的收尾各断开一次。
        coVerify(exactly = 2) { client.disconnect() }
    }

    @Test
    fun `a fallback that fails on its own hands the engine the original error and keeps the FAILED phase`() =
        runTest(dispatcher) {
            val original = LinkageError("boom")
            val (action, plan) = confirmedPlan()
            val fallbackCancellation = CancellationException("cancel-fallback-snapshot")
            val disconnectCancellation = CancellationException("cancel-disconnect")
            coEvery { client.connect(any(), any()) } throws original
            coEvery { relations.updateLastSync(any(), any()) } throws fallbackCancellation
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = checkNotNull(escapeOf { executeConfirmedDeleteViaRunKey(action, plan) })

            // Engine 不改写优先级：兜底已发布 FAILED 后自己的快照再抛取消，转交的仍是原始 Error。
            assertSame(original, unwrap(thrown))
            assertEquals(
                listOf<Throwable>(fallbackCancellation, disconnectCancellation), suppressedOf(thrown)
            )
            assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
            assertFalse(engine.progress.value.isRunning)
            // 干跑的 finally 与执行器的收尾各断开一次。
            coVerify(exactly = 2) { client.disconnect() }
        }

    @Test
    fun `confirmed delete holds configuration write mutex across remote quarantineAndDelete`() = runTest(dispatcher) {
        val (action, plan) = confirmedPlan()
        coEvery { playback.getByVideoId(row.id) } returns PlaybackRecordEntity(videoItemId = row.id, isTrashed = true)
        coEvery { port.removeConfirmedFiles(any()) } returns DeleteOutcome.Removed
        coEvery { repository.deleteMediaRecord(any()) } returns Unit
        var configMutexHeld = false
        var guardSucceeded = false
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } coAnswers {
            configMutexHeld = SyncConfigurationWrites.mutex.isLocked
            // 守卫是第 5 个业务参数（下标 4）；MockK 对 suspend 调用会在末尾追加续体，不能按下标 5 取。
            val stillAuthorized = arg<suspend () -> Boolean>(4)
            // 复核守卫在已持有 mutex 的整轮内运行，不得再次取锁造成死锁。
            guardSucceeded = stillAuthorized() && isConfirmedRemoteDeleteCurrent(firstArg())
        }

        val receipt = executeConfirmedDeleteViaRunKey(action, plan)

        assertEquals(SyncRunOutcome.SUCCESS, receipt.outcome)
        assertEquals(true, configMutexHeld)
        assertEquals(true, guardSucceeded)
        assertFalse(SyncConfigurationWrites.mutex.isLocked)
    }
}

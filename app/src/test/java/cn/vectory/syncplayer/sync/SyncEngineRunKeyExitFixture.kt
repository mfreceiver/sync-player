package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.data.repository.unwrapCoroutineRecovery
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before

/**
 * Q1 RunKey 紧急收尾测试共用的装配（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
 * 仓库、DAO、存储端口与远端客户端的替身与 [SyncEngineFailureBookkeepingTest] 相同，另把接手的
 * `pending_sync_action` 行存在内存里（[persisted]），用来断言实存行。
 *
 * [EngineBoom] 是测试专用的 Error：生产代码不抛它，只用来模拟越过 `catch (e: Exception)` 的 Throwable。
 */
open class SyncEngineRunKeyExitFixture {
    internal class EngineBoom(message: String = "q1-exit") : Error(message)

    /**
     * DAO 闸门：挂起的 DAO 调用在 [arrive] 等到放行才继续。到达时把当时的回执交给测试；
     * [failWith] 非空时放行后抛出它。
     */
    internal class DaoGate(private val failWith: Throwable? = null) {
        private val reached = Channel<SyncRunReceipt?>(Channel.UNLIMITED)
        private val release = CompletableDeferred<Unit>()

        /** DAO 调用方执行：报告到达时的回执，等到放行；随后抛出 [failWith]（为 null 时正常返回）。 */
        suspend fun arrive(receipt: SyncRunReceipt?) {
            reached.send(receipt)
            release.await()
            failWith?.let { throw it }
        }

        /** 测试侧：等到 DAO 调用进入闸门（虚拟时间 5 秒内没有到达即失败），返回那一刻可见的本 key 回执。 */
        suspend fun awaitArrival(): SyncRunReceipt? = withTimeout(5_000) { reached.receive() }

        /** 测试侧：放行。 */
        fun open() {
            release.complete(Unit)
        }
    }

    internal val repository = mockk<VideoRepository>()
    internal val playback = mockk<PlaybackRepository>()
    internal val relations = mockk<SyncRelationRepository>(relaxed = true)
    internal val sources = mockk<SyncSourceRepository>()
    internal val logs = mockk<SyncLogRepository>(relaxed = true)
    internal val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    internal val factory = mockk<RemoteFileClientFactory> { every { create(SyncProtocol.SMB) } returns client }
    internal val paths = StoragePaths(mockk(relaxed = true))
    internal val context = mockk<Context>(relaxed = true)
    internal val port = mockk<SyncStoragePort>()

    init {
        // 合并扫描（阶段 2）每次 dry run 都读回收站集合；严格 mock 必须显式桩空。
        coEvery { playback.getTrashed() } returns emptyList()
    }
    internal val dispatcher = StandardTestDispatcher()
    internal val pending = mockk<PendingSyncActionDao>(relaxed = true)
    internal val sweeper = mockk<StaleGenerationSweeper>(relaxed = true)
    internal var persisted = emptyList<PendingSyncActionEntity>()
    internal var loggerMocked = false

    /** RunKey 收尾探针按发生顺序记下的定点。 */
    internal val exitTrace = mutableListOf<SyncEngine.RunKeyExitPoint>()

    /** 进度发布器每次写帧之后记下的帧。 */
    internal val frames = mutableListOf<cn.vectory.syncplayer.data.model.SyncProgress>()

    internal lateinit var engine: SyncEngine
    private var nextRowId = 0L

    @Before
    fun setUpFixture() {
        val relation = SyncRelation(id = 1, name = "r", syncSourceId = 2, remotePath = "/", localBasePath = "")
        val source = SyncSource(
            id = 2, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445, username = "u", password = "p"
        )
        engine = SyncEngine(
            sources, relations, repository, playback, logs, mockk(), mockk(),
            pending, factory, paths, context, dispatcher, port, staleGenerationSweeper = sweeper,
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
        every { port.isExternalVolume(any()) } returns false
        engine.runKeyExitProbe = { exitTrace += it }
        engine.progressPublisher.frameWriteProbe = { point, frame ->
            if (point == SyncProgressPublisher.FrameWritePoint.AFTER_WRITE) frames += frame
        }
    }

    @After
    fun tearDownFixture() {
        if (loggerMocked) {
            unmockkObject(DebugLogger)
            loggerMocked = false
        }
    }

    /** 接手行的当前状态，按行序。 */
    internal fun rowStatuses(): List<String> = persisted.map { it.status }

    /** 关系 1 当前可见的回执；没有发布过时为 null。 */
    internal fun receipt(): SyncRunReceipt? = engine.runReceipts.value[1]

    /** 跑一次已出队的 key，返回逃出的异常；正常交回时为 null。 */
    internal suspend fun escaped(key: RunKey): Throwable? =
        runCatching { engine.consumeAndExecute(key) }.exceptionOrNull()

    /**
     * 逃出 [escaped] 的就是 [original]：测试调度器的栈恢复会给跨 `withContext(NonCancellable)` 的异常套一层
     * 同类型副本，按仓库惯例先剥掉这一层（`unwrapCoroutineRecovery`）再比对象身份。
     */
    internal fun assertEscaped(original: Throwable, thrown: Throwable?) {
        assertSame(original, unwrapCoroutineRecovery(checkNotNull(thrown)))
    }

    /** 丢掉入队（干跑）期间记下的远端连接调用，只保留之后的。 */
    internal fun forgetRecordedCalls() {
        clearMocks(client, pending, recordedCalls = true, answers = false)
    }

    /** 让 `DebugLogger` 成为对象替身（teardown 撤销）：[onError]／[onWarning] 非空时对应的调用抛它，其余为空操作。 */
    internal fun debugLoggerThrows(onError: Error? = null, onWarning: Error? = null) {
        mockkObject(DebugLogger)
        loggerMocked = true
        every { DebugLogger.i(any(), any()) } returns Unit
        every { DebugLogger.d(any(), any()) } returns Unit
        every { DebugLogger.w(any(), any(), any()) } returns Unit
        every { DebugLogger.e(any(), any(), any()) } returns Unit
        onError?.let { boom -> every { DebugLogger.e(any(), any(), any()) } throws boom }
        onWarning?.let { boom -> every { DebugLogger.w(any(), any(), any()) } throws boom }
    }

    /** 探针照常记录定点；[point] 第一次到达时先抛 [boom]，之后放行。 */
    internal fun throwOnceAt(point: SyncEngine.RunKeyExitPoint, boom: Error) {
        throwAt(point to Once(boom))
    }

    /** 探针照常记录定点；每次到达 [point] 都抛 [boom]。 */
    internal fun throwAlwaysAt(point: SyncEngine.RunKeyExitPoint, boom: Error) {
        throwAt(point to Always(boom))
    }

    /** 探针照常记录定点；每次到达 [failures] 里的定点都按 [Once]／[Always] 抛出。 */
    internal fun throwAt(vararg failures: Pair<SyncEngine.RunKeyExitPoint, Arm>) {
        val byPoint = failures.toMap()
        engine.runKeyExitProbe = { hit ->
            exitTrace += hit
            byPoint[hit]?.let { it.fire() }
        }
    }

    /** 闸门探针抛异常的方式：[Once] 只抛第一次，[Always] 每次都抛。 */
    internal sealed interface Arm {
        fun fire()
    }

    /** [boom] 只在定点第一次到达时抛出。 */
    internal class Once(private val boom: Throwable) : Arm {
        private var armed = true
        override fun fire() {
            if (!armed) return
            armed = false
            throw boom
        }
    }

    /** 每次到达都抛 [boom]。 */
    internal class Always(private val boom: Throwable) : Arm {
        override fun fire() = throw boom
    }

    /** 只留紧急收尾三步的入口定点，按发生顺序。 */
    internal fun emergencySteps(): List<SyncEngine.RunKeyExitPoint> =
        exitTrace.filter {
            it in setOf(
                SyncEngine.RunKeyExitPoint.EXIT_RECEIPT,
                SyncEngine.RunKeyExitPoint.EXIT_PROGRESS,
                SyncEngine.RunKeyExitPoint.EXIT_CLEANUP,
            )
        }

    /** 进度帧写入：[matches] 的帧在写入生效之前抛 [boom]。 */
    internal fun frameWriteFailsBefore(boom: Error, matches: (SyncProgress) -> Boolean) {
        engine.progressPublisher.frameWriteProbe = { point, frame ->
            if (point == SyncProgressPublisher.FrameWritePoint.BEFORE_WRITE && matches(frame)) throw boom
        }
    }

    /** 进度帧写入：[matches] 的帧在写入生效之后抛 [boom]。 */
    internal fun frameWriteFailsAfter(boom: Error, matches: (SyncProgress) -> Boolean) {
        engine.progressPublisher.frameWriteProbe = { point, frame ->
            if (point == SyncProgressPublisher.FrameWritePoint.AFTER_WRITE && matches(frame)) throw boom
        }
    }

    /** 让空间预检报告卷不可用（终态码 STORAGE_UNAVAILABLE，管线不启动任何动作）。 */
    internal fun reportVolumeUnavailable() {
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Unavailable(SyncErrorCode.STORAGE_UNAVAILABLE)
    }

    /** 入队一份由真实 dry run 得到的确认计划：恰好一个下载（[confirmed] 为 false 时不带确认计划）。 */
    internal suspend fun queueOneDownloadPlan(confirmed: Boolean = true): RunKey {
        coEvery { repository.getBySyncRelationId(1) } returns emptyList()
        val (review, task) = mirrorPlan(DOWNLOAD)
        return queue(review, task, confirmed)
    }

    /** 入队一份由真实 dry run 得到的确认计划：[remote] 一个下载，加一个本地独有的镜像副本删除。 */
    internal suspend fun queueDownloadAndMirrorRemovalPlan(remote: RemoteFile = DOWNLOAD): RunKey {
        val mirrorRow = VideoItemEntity(
            id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10
        )
        coEvery { repository.getBySyncRelationId(1) } returns listOf(mirrorRow)
        coEvery { port.probeFinalized(mirrorRow.id, mirrorRow.fileSize) } returns MediaProbeState.VALID
        coEvery { port.resolveRemovalRef(mirrorRow.id) } returns RefResolution.Ready(
            (classifyRemovalRef(mirrorRow, null) as RefResolution.Ready).snapshot
        )
        every { port.isVolumeAvailable(mirrorRow.volumeId) } returns true
        coEvery { client.probePresence(mirrorRow.relativePath) } returns RemotePresence.ProvenAbsent
        val (review, task) = mirrorPlan(remote, deletes = 1)
        return queue(review, task)
    }

    /** 给关系 1 留下另一 nonce 的旧回执：旧 key 入队后立即被拒收，行与队列回到可重新入队的状态。 */
    internal suspend fun publishReceiptForAnOlderKey() {
        val key = queueOneDownloadPlan(confirmed = false)
        engine.rejectQueuedRun(key)
    }

    /** Stubs the one download of the queued plan so that it succeeds end to end. */
    internal fun stubSuccessfulDownload() {
        coEvery { repository.upsert(any()) } returns 20L
        val attempt = SyncWriteAttempt(SyncStorageRef(20, "internal", plainSize = 20), "attempt")
        coEvery { port.newAttempt(20, SyncVolumeTarget.INTERNAL, 20) } returns attempt
        coEvery { port.openWriteSink(attempt) } answers { java.io.ByteArrayOutputStream() }
        coEvery {
            client.downloadConfirmedTo(DOWNLOAD.path, RemoteDownloadVersion(20, 1000), any(), any())
        } returns true
        coEvery { port.finalize(attempt) } returns true
        coEvery { port.verifyReadable(attempt) } returns Unit
        coEvery { port.updateSyncStorageMetadata(attempt, null, 20, 1000, any()) } returns 1
    }

    /** 让 DAO 的 `markCancelled` 每次都挂到 [gate]：放行且闸门不带故障时才改行状态。 */
    internal fun holdMarkCancelledAt(gate: DaoGate) {
        coEvery { pending.markCancelled(1) } coAnswers {
            gate.arrive(receipt())
            persisted = persisted.withStatus("RUNNING", "CANCELLED")
        }
    }

    /** 让 DAO 的 `markCancelled` 只失败一次：第一次抛 [boom]，之后恢复成普通桩。 */
    internal fun markCancelledFailsOnce(boom: Throwable) {
        var armed = true
        coEvery { pending.markCancelled(1) } coAnswers {
            if (armed) {
                armed = false
                throw boom
            }
            persisted = persisted.withStatus("RUNNING", "CANCELLED")
        }
    }

    internal fun List<PendingSyncActionEntity>.withStatus(from: String, to: String) =
        map { row -> if (row.status == from) row.copy(status = to) else row }

    /** 跑一次镜像 dry run（远端只有 [remote]；本地行由调用方先桩好），返回它的计划。 */
    private suspend fun mirrorPlan(
        remote: RemoteFile,
        downloads: Int = 1,
        deletes: Int = 0,
    ): Pair<DryRunResult, PendingSyncTask> {
        coEvery { client.listFiles("/") } returns listOf(remote)
        coEvery { repository.getByRelativePathAndRelationId(remote.path, 1) } returns null
        coEvery { port.snapshotDefaultVolume() } returns SyncVolumeTarget.INTERNAL
        coEvery { port.ownedDatasetId() } returns "dataset"
        coEvery { port.usableSpace(any()) } returns SyncSpaceOutcome.Available(10_000_000L)
        val review = engine.dryRunReview(1)
        assertEquals(downloads, review.toDownload.size)
        assertEquals(deletes, review.toDelete.size)
        return review to PendingSyncTask(1, "r", "", review.toDownload, review.toDelete)
    }

    /** 以新的 RunKey 入队 [task]；[confirmed] 为 false 时不带确认计划。 */
    private suspend fun queue(review: DryRunResult, task: PendingSyncTask, confirmed: Boolean = true): RunKey {
        val key = RunKey(1)
        task.runKey = key
        if (confirmed) {
            task.confirmedPlan =
                ConfirmedMirrorPlan(1, 1, checkNotNull(review.evidence), review.toDownload + review.toDelete)
        }
        engine.setPendingTask(task)
        assertEquals(List(task.toDownload.size + task.toDelete.size) { "PENDING" }, rowStatuses())
        return key
    }

    private companion object {
        val DOWNLOAD = RemoteFile("next.mp4", "next.mp4", false, 20, 1000)
    }
}

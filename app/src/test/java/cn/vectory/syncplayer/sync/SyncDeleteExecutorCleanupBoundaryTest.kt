package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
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
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Sol 第 10 轮（MAJOR 1、2）：删除执行器的失败处理与收尾断开经 `CleanupBoundary` 接线后的优先异常契约。
 *
 * 修复前，FAILED / CANCELLED 终态发布只把取消与 `Error` 当作在飞异常：发布抛出的普通异常顶替原始异常
 * （业务码丢失、运行取消丢失）；兜底分支一进来就丢掉原始 `Error`，随后的诊断 / 发布 / 快照再失败时它就没了。
 *
 * 夹具镜像 [SyncDeleteExecutorInFlightExceptionTest]；断言异常同一性（`assertSame`）、suppressed 的层级与顺序、
 * 结果码与计数、调用次数、断开 WARN 条数，不涉及任何用户文案。
 */
class SyncDeleteExecutorCleanupBoundaryTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val client = mockk<cn.vectory.syncplayer.sync.smb.SmbFileClient>(relaxed = true)
    private val storagePaths = mockk<StoragePaths>()
    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
    private val context = mockk<android.content.Context>(relaxed = true)
    private val authorizations = DeleteAuthorizations()

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
        username = "u", password = "p"
    )
    private val action = SyncAction(SyncActionType.DELETE_BOTH, "a.mp4", 10L, 0L)

    @Before
    fun resetLog() = DebugLogger.clear()

    @After
    fun restoreLogBackend() = unmockkObject(DebugLogger)

    /** 执行器绑定给定的进度发布器与删除授权表（默认用例注入会在终态发布时抛异常的时钟）。 */
    private fun executorWith(
        publisher: SyncProgressPublisher = SyncProgressPublisher(),
        deleteAuthorizations: DeleteAuthorizations = authorizations,
    ) = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
        deleteAuthorizations = deleteAuthorizations,
    )

    /** 失败处理分支的入口：循环前的 `connect` 抛出 [failure]。 */
    private fun stubCatchAllEntry(failure: Throwable) {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws failure
    }

    private fun ownedRow() =
        VideoItemEntity(id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

    /** 全成功的删除：授权、本地行、存储删除与远端 ack 全部就绪。 */
    private fun stubAllOkDelete() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        every { storagePaths.toPathUnderBase(any(), any()) } returns "videos/a.mp4"
        val row = ownedRow()
        coEvery { videoRepository.getById(7L) } returns row
        coEvery { videoRepository.getByRelativePathAndRelationId("a.mp4", 1L) } returns row
        coEvery { playbackRepository.getByVideoId(7L) } returns PlaybackRecordEntity(videoItemId = 7L, isTrashed = true)
        authorizations.add(
            action, DeleteAuthorization(DeleteEndpoint.from(source, "revision", relation), row, "videos/a.mp4", "scan")
        )
        coEvery { store.delete(7L) } returns true
        coEvery { store.deleteThumb(7L) } returns true
        coEvery { store.checkExistence(7L) } returns MediaExistence.EXISTS
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.EXISTS
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
    }

    /**
     * 注入时钟在失败处理分支发布终态时抛出 [failure]：`SyncProgressPublisher` 每次相位变化读一次时钟，
     * 第 1 次是循环前的 DELETING 起始进度，第 2 次是处理分支的终态发布（FAILED / CANCELLED）。
     */
    private fun publisherFailingAtTerminalPublish(failure: Throwable): SyncProgressPublisher {
        var clockReads = 0
        return SyncProgressPublisher(currentTimeMs = {
            clockReads++
            if (clockReads == TERMINAL_PUBLISH_CLOCK_READ) throw failure
            0L
        })
    }

    private suspend fun escapeOf(sut: SyncDeleteExecutor): Throwable? = try {
        sut.executeDeleteRunLocked(1L, listOf(action))
        null
    } catch (e: Throwable) {
        e
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）：两种形态都算「原样传播」，按 cause 链的根节点比对同一性。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private fun suppressedOf(thrown: Throwable): List<Throwable> = unwrap(thrown).suppressed.map { unwrap(it) }

    /** 守卫写的断开 WARN：固定标签前缀（`SyncSafeLog.failure` 只格式化标签、异常类别与错误码）。 */
    private fun disconnectWarnings() =
        DebugLogger.snapshot().filter { it.level == DebugLogger.Level.WARN && it.message.startsWith(DISCONNECT_LABEL) }

    // ---- MAJOR 1：终态发布抛出的普通异常不得顶替原始异常

    @Test
    fun `a business failure survives an ordinary FAILED publish failure and a disconnect cancellation`() = runTest {
        val business = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        stubCatchAllEntry(business)
        val publishFailure = IllegalStateException("publish")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith(publisherFailingAtTerminalPublish(publishFailure))))

        // 调用方拿到的仍是原 SyncException（原码可读）；发布异常与断开取消按发生顺序挂在它下面。
        assertSame(business, unwrap(thrown))
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, (unwrap(thrown) as SyncException).code)
        assertEquals(listOf<Throwable>(publishFailure, disconnectCancellation), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a run cancellation survives an ordinary CANCELLED publish failure`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val publishFailure = IllegalStateException("publish")

        val thrown = checkNotNull(escapeOf(executorWith(publisherFailingAtTerminalPublish(publishFailure))))

        // 断开成功：保留运行取消，发布异常挂在它下面。
        assertSame(cancellation, unwrap(thrown))
        assertEquals(listOf<Throwable>(publishFailure), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
    }

    // ---- MAJOR 2：兜底分支不得丢掉原始 Error

    @Test
    fun `the original error survives a cancelling fallback snapshot and a disconnect cancellation`() = runTest {
        stubAllOkDelete()
        val snapshotError = OutOfMemoryError("oom-success")
        val fallbackSnapshotCancellation = CancellationException("cancel-fallback-snapshot")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        // 成功快照抛 Error：落入兜底；兜底自己的快照写入再抛取消。
        var snapshotWrites = 0
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } answers {
            snapshotWrites++
            if (snapshotWrites == 1) throw snapshotError
            throw fallbackSnapshotCancellation
        }
        coEvery { client.disconnect() } throws disconnectCancellation

        val publisher = SyncProgressPublisher()
        val thrown = checkNotNull(escapeOf(executorWith(publisher)))

        // 原 Error 胜出：兜底快照的取消与断开的取消按序挂在它下面；终态相位停在兜底已发布的 FAILED。
        assertSame(snapshotError, unwrap(thrown))
        assertEquals(
            listOf<Throwable>(fallbackSnapshotCancellation, disconnectCancellation), suppressedOf(thrown)
        )
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `the original error survives a failing fallback diagnostic and a disconnect cancellation`() = runTest {
        val original = LinkageError("boom")
        stubCatchAllEntry(original)
        val diagnosticError = OutOfMemoryError("oom-diagnostic")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation
        mockkObject(DebugLogger)
        try {
            every { DebugLogger.e(any(), any(), any()) } throws diagnosticError

            val thrown = checkNotNull(escapeOf(executorWith()))

            // 诊断是兜底的第一步：它再抛 Error 时较早的 Error 胜出，两者都挂在原 Error 下。
            assertSame(original, unwrap(thrown))
            assertEquals(listOf<Throwable>(diagnosticError, disconnectCancellation), suppressedOf(thrown))
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            unmockkObject(DebugLogger)
        }
    }

    // ---- 回归锁：修复前后都必须通过

    @Test
    fun `a disconnect error takes over a run cancellation without a disconnect warning`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val disconnectError = OutOfMemoryError("oom-disconnect")
        coEvery { client.disconnect() } throws disconnectError

        val publisher = SyncProgressPublisher()
        val thrown = checkNotNull(escapeOf(executorWith(publisher)))

        // 后来的 Error 可以接任：原取消挂在它下面；有在飞异常时这条路径不另记断开 WARN。
        assertSame(disconnectError, unwrap(thrown))
        assertEquals(listOf<Throwable>(cancellation), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
        assertEquals(0, disconnectWarnings().size)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
    }

    @Test
    fun `a healthy fallback returns FAILED with UNKNOWN counts`() = runTest {
        stubCatchAllEntry(LinkageError("boom"))
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }

        val publisher = SyncProgressPublisher()
        val result = executorWith(publisher).executeDeleteRunLocked(1L, listOf(action))

        // 入口在循环前：没有任何动作开始，全部计为 notStarted。
        val counts = RunCounts(notStarted = 1, code = SyncErrorCode.UNKNOWN)
        assertEquals(BothEndsDeleteResult(SyncRunOutcome.FAILED, counts), result)
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, SyncErrorCode.UNKNOWN.name)), attempts)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `the boolean entry reports failure after a healthy fallback`() = runTest {
        stubCatchAllEntry(LinkageError("boom"))

        assertFalse(executorWith().executeDeleteLocked(1L, listOf(action)))
    }

    @Test
    fun `delete authorizations are cleared once before the client is disconnected`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val authorizations = mockk<DeleteAuthorizations>(relaxed = true)

        executorWith(deleteAuthorizations = authorizations).executeDeleteRunLocked(1L, listOf(action))

        verify(exactly = 1) { authorizations.clear() }
        coVerify(exactly = 1) { client.disconnect() }
        coVerifyOrder { authorizations.clear(); client.disconnect() }
    }

    @Test
    fun `an ordinary disconnect failure without an in-flight failure is warned once and keeps the receipt`() =
        runTest {
            stubAllOkDelete()
            coEvery { client.disconnect() } throws IllegalStateException("transport")

            val result = executorWith().executeDeleteRunLocked(1L, listOf(action))

            assertEquals(BothEndsDeleteResult(SyncRunOutcome.SUCCESS, RunCounts(done = 1)), result)
            assertEquals(1, disconnectWarnings().size)
            coVerify(exactly = 1) { client.disconnect() }
        }

    // ---- P2：通用失败分支的终态按运行计数映射，进度 / lastSync / 结果三渠道一致

    @Test
    fun `an ordinary exception after one completed action settles progress snapshot and result to PARTIAL_FAILED`() =
        runTest {
            stubAllOkDelete()
            val second = SyncAction(SyncActionType.DELETE_BOTH, "b.mp4", 10L, 0L)
            val secondRow =
                VideoItemEntity(id = 8, syncRelationId = 1L, relativePath = "b.mp4", fileName = "b.mp4", fileSize = 10)
            coEvery { videoRepository.getById(8L) } returns secondRow
            coEvery { videoRepository.getByRelativePathAndRelationId("b.mp4", 1L) } returns secondRow
            val secondAuthorization =
                DeleteAuthorization(
                    DeleteEndpoint.from(source, "revision", relation),
                    secondRow,
                    "videos/b.mp4",
                    "scan",
                )
            authorizations.add(second, secondAuthorization)
            val snapshots = mutableListOf<SyncOutcome>()
            coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { snapshots.add(secondArg()) }
            // 第 2 个动作的起始进度登记在逐项 try 之外：抛出的普通异常进入通用失败分支，此时已有 1 个完成项。
            // SMB 单 lane 串行消费，a.mp4 完成后才会登记 b.mp4。
            val publisher = spyk(SyncProgressPublisher())
            every { publisher.beginDelete(eq("b.mp4"), any(), any(), any(), any()) } throws
                IllegalStateException("progress")

            val result = executorWith(publisher).executeDeleteRunLocked(1L, listOf(action, second))

            assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
            assertEquals(RunCounts(done = 1, notStarted = 1, code = SyncErrorCode.UNKNOWN), result.counts)
            assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
            assertFalse(publisher.value.isRunning)
            assertEquals(1, publisher.value.completedFiles)
            val expected = SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, errorCode = SyncErrorCode.UNKNOWN.name)
            assertEquals(listOf(expected), snapshots)
        }

    private companion object {
        /** 时钟的第 2 次读取 = 失败处理分支的终态发布（第 1 次是循环前的 DELETING 起始进度）。 */
        const val TERMINAL_PUBLISH_CLOCK_READ = 2

        /** 收尾断开的安全日志标签（守卫按「<标签> failed: …」记一次 WARN）。 */
        const val DISCONNECT_LABEL = "DELETE_BOTH disconnect"
    }
}

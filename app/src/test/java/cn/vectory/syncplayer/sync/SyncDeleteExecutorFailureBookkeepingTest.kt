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
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Stage 11c / ADR-025：删除执行器通用失败处理分支（`catch (e: Exception)`）里的簿记写入是 best-effort。
 *
 * 该分支一旦接手，运行结果已经确定（FAILED + 携带的错误码）。其后两笔写入——`lastSync` 快照与
 * `DELETE_BOTH` 失败历史行——只是簿记：写入抛普通 Exception 时只尝试记日志（SyncSafeLog：仅类名/码）；
 * 日志后端正常返回时，返回值仍是携带码的 `BothEndsDeleteResult(FAILED, counts(<真实码>))`，
 * 且不跳过其后仍可执行的簿记。
 * 簿记调用抛出的 CancellationException 原样传播（CE-first）。
 *
 * 分支入口沿用 `SyncDeleteExecutorTest` 的 `delete flow catch-all FAILED preserves counters`：
 * 循环前的 `connect` 即抛出，此时没有任何删除动作开始（notStarted = 1）。
 *
 * Stage 11d / ADR-027 把同一规则延伸到循环之后、返回成功 / 部分失败结果之前的终态簿记
 * （`lastSync` 快照与旧日志清理）：结果在此之前已经定下，写入抛普通 Exception 时只尝试记日志，
 * 日志后端正常返回时返回值与进度终态不变——全成功仍是 SUCCESS / COMPLETED，带复审码的轮次仍是
 * PARTIAL_FAILED + 原码。
 * 这一组沿用 `SyncDeleteExecutorTest.stubBasics` 的授权夹具，让唯一的删除动作走到远端 ack 与本地删除。
 *
 * Stage 11e / ADR-028 把同一规则延伸到 `finally` 里的 `client.disconnect()`：无论轮次以成功、
 * 部分失败还是失败收尾，结果与进度终态在进入 `finally` 之前都已经定下，断开抛出的非取消异常只记
 * 一条安全日志，不替换返回值（此前只有带复审码的轮次会吞掉它）。生产客户端的 `disconnect()` 自己
 * 吞掉 `Exception`，这里由桩直接抛出。取消优先级不变：运行自身的取消优先于断开失败，断开抛出的
 * CancellationException 原样传播。
 *
 * 用例分组：失败处理分支——第一条为基线（修复前后都必须通过），其后为红用例（修复前失败），
 * 最后为 CE-first 回归锁；成功 / 部分失败分支——两条红用例，其后为 pin 与两条 CE-first 回归锁
 * （修复前后都必须通过）；`finally` 里的断开——三条红用例（修复前：异常替换返回值）、一条安全
 * 日志断言，其后为两条 CE 优先级回归锁（修复前后都必须通过）。
 */
class SyncDeleteExecutorFailureBookkeepingTest {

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
    private val publisher = SyncProgressPublisher()
    private val authorizations = DeleteAuthorizations()
    private val sut = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
        deleteAuthorizations = authorizations,
    )

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
        username = "u", password = "p"
    )
    private val action = SyncAction(SyncActionType.DELETE_BOTH, "a.mp4", 10L, 0L)

    /** 通用失败处理分支的入口：循环前的 `connect` 抛出 [failure]。 */
    private fun stubCatchAllEntry(failure: Throwable) {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.connect(any(), any()) } throws failure
    }

    private fun carriedResult(code: SyncErrorCode) =
        BothEndsDeleteResult(SyncRunOutcome.FAILED, RunCounts(notStarted = 1, code = code))

    private fun ownedRow() =
        VideoItemEntity(id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

    /**
     * 成功 / 部分失败分支的入口（夹具同 `SyncDeleteExecutorTest.stubBasics`）：授权、本地行与存储删除
     * 全部就绪，唯一的删除动作能否拿到远端 ack 由用例自己对 `quarantineAndDelete` 打桩决定。
     */
    private fun stubAuthorizedDelete() {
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
    }

    /** 全成功的删除：远端 ack 到位，随后本地删除成功。 */
    private fun stubAllOkDelete() {
        stubAuthorizedDelete()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
    }

    /** 记录每次 lastSync 快照写入尝试的 [SyncOutcome]。 */
    private fun recordSnapshotAttempts(): MutableList<SyncOutcome> {
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers { attempts.add(secondArg()) }
        return attempts
    }

    /** 同 [recordSnapshotAttempts]，但每次写入都抛 [exception]。 */
    private fun snapshotWriteAlwaysThrows(exception: Throwable): MutableList<SyncOutcome> {
        val attempts = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            attempts.add(secondArg())
            throw exception
        }
        return attempts
    }

    private suspend fun executeCapturingEscape(): Throwable? = try {
        sut.executeDeleteRunLocked(1L, listOf(action))
        null
    } catch (e: Throwable) {
        e
    }

    /** 协程栈恢复可能复制异常（同类型、cause = 原始异常）；两种形态都算「原样传播」。 */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private fun verifyFailedHistoryLine(exactly: Int) {
        coVerify(exactly = exactly) { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) }
    }

    private fun bookkeepingFailureLogs(prefix: String): List<DebugLogger.LogEntry> =
        DebugLogger.snapshot().filter { it.message.startsWith(prefix) }

    /** 簿记失败日志恰一条 WARN：以操作标签开头、含异常类名、不含异常 message（敏感红线：只记类名/码）。 */
    private fun assertBookkeepingFailureLoggedOnce(prefix: String, errorClass: String = "IOException") {
        val logs = bookkeepingFailureLogs(prefix)
        assertEquals("bookkeeping failure log entries: $logs", 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains(errorClass))
        assertFalse(logs.single().message.contains("db"))
    }

    private fun assertTerminalFailedProgress() {
        assertEquals(SyncPhase.FAILED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(1, publisher.value.totalFiles)
    }

    // ------------------------------------------------------------------ 基线

    @Test
    fun `generic handler persists its code and history line when bookkeeping is healthy`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val attempts = recordSnapshotAttempts()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        assertTerminalFailedProgress()
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED")), attempts)
        verifyFailedHistoryLine(exactly = 1)
    }

    // ------------------------------------------------------------------ lastSync 快照（红用例）

    @Test
    fun `generic handler keeps the carried code and counts when the snapshot write throws`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws IOException("db")
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        assertTerminalFailedProgress()
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED"))
        }
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed")
    }

    @Test
    fun `generic handler keeps the carried code when the snapshot write throws a sync exception`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DELETE)
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed", errorClass = "SyncException")
    }

    @Test
    fun `generic handler keeps an UNKNOWN code when the carried failure has no code`() = runTest {
        stubCatchAllEntry(IllegalStateException("transport"))
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws IOException("db")
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.UNKNOWN), result)
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed")
    }

    // ------------------------------------------------------------------ DELETE_BOTH 失败历史行（红用例）

    @Test
    fun `generic handler keeps the carried code and counts when the history line throws`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        coEvery { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) } throws IOException("db")
        val attempts = recordSnapshotAttempts()
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        assertTerminalFailedProgress()
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED")), attempts)
        verifyFailedHistoryLine(exactly = 1)
        assertBookkeepingFailureLoggedOnce("delete history bookkeeping failed")
    }

    @Test
    fun `generic handler keeps the carried code when the history line throws a sync exception`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        coEvery { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DELETE)
        val attempts = recordSnapshotAttempts()
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED")), attempts)
        assertBookkeepingFailureLoggedOnce("delete history bookkeeping failed", errorClass = "SyncException")
    }

    // ------------------------------------------------------------------ CE-first（回归锁：修复前后都必须通过）

    @Test
    fun `cancellation exception from the snapshot write of the generic handler propagates`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val cancellation = CancellationException("cancel-bookkeeping")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        verifyFailedHistoryLine(exactly = 0)
        assertTrue(bookkeepingFailureLogs("lastSync bookkeeping failed").isEmpty())
    }

    @Test
    fun `cancellation exception from the history line of the generic handler propagates`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val cancellation = CancellationException("cancel-bookkeeping")
        val attempts = recordSnapshotAttempts()
        coEvery { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED")), attempts)
        assertTrue(bookkeepingFailureLogs("delete history bookkeeping failed").isEmpty())
    }

    // ------------------------------------------------- 成功 / 部分失败分支：lastSync 快照（红用例）

    @Test
    fun `all-ok delete stays SUCCESS with its counts when the snapshot write throws`() = runTest {
        stubAllOkDelete()
        val attempts = snapshotWriteAlwaysThrows(IOException("db"))
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(BothEndsDeleteResult(SyncRunOutcome.SUCCESS, RunCounts(done = 1)), result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        // 只有 SUCCESS 快照被递交过：绝不再补写一份 FAILED。
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.SUCCESS)), attempts)
        coVerify(exactly = 1) { syncLogRepository.clearOldLogs() }
        verifyFailedHistoryLine(exactly = 0)
        assertBookkeepingFailureLoggedOnce("lastSync bookkeeping failed")
    }

    // ------------------------------------------------- 成功 / 部分失败分支：旧日志清理（红用例）

    @Test
    fun `all-ok delete stays SUCCESS when old-log pruning throws`() = runTest {
        stubAllOkDelete()
        coEvery { syncLogRepository.clearOldLogs() } throws IOException("db")
        DebugLogger.clear()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertEquals(BothEndsDeleteResult(SyncRunOutcome.SUCCESS, RunCounts(done = 1)), result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.SUCCESS))
        }
        coVerify(exactly = 1) { syncLogRepository.clearOldLogs() }
        verifyFailedHistoryLine(exactly = 0)
        assertBookkeepingFailureLoggedOnce("old-log pruning failed")
    }

    // ------------------------------------------------- 成功 / 部分失败分支：带复审码的轮次（pin：修复前后都必须通过）

    @Test
    fun `review-coded delete keeps PARTIAL_FAILED and its counts when the snapshot write throws`() = runTest {
        stubAuthorizedDelete()
        // 远端删除失败：动作计为 uncertain、轮次携带复审码，循环中断后走到部分失败分支。
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws
            SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        val attempts = snapshotWriteAlwaysThrows(IOException("db"))

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        val counts = RunCounts(uncertain = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED)
        assertEquals(BothEndsDeleteResult(SyncRunOutcome.PARTIAL_FAILED, counts), result)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(listOf(SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, "REMOTE_DELETE_FAILED")), attempts)
    }

    // --------------------------------- 成功 / 部分失败分支：CE-first（pin：修复前后都必须通过）

    @Test
    fun `cancellation exception from the success snapshot propagates`() = runTest {
        stubAllOkDelete()
        val cancellation = CancellationException("cancel-bookkeeping")
        val attempts = snapshotWriteAlwaysThrows(cancellation)
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        // CE 不被 best-effort 吞掉，也不被记成簿记失败，更不会落入通用失败分支。
        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(SyncOutcome(SyncOutcome.Status.SUCCESS), attempts.first())
        assertTrue(bookkeepingFailureLogs("lastSync bookkeeping failed").isEmpty())
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `cancellation exception from old-log pruning propagates`() = runTest {
        stubAllOkDelete()
        val cancellation = CancellationException("cancel-bookkeeping")
        val attempts = recordSnapshotAttempts()
        coEvery { syncLogRepository.clearOldLogs() } throws cancellation
        DebugLogger.clear()

        val thrown = executeCapturingEscape()

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        // 快照写入先于旧日志清理，且不因后者的取消而回滚。
        assertEquals(SyncOutcome(SyncOutcome.Status.SUCCESS), attempts.first())
        assertTrue(bookkeepingFailureLogs("old-log pruning failed").isEmpty())
        verifyFailedHistoryLine(exactly = 0)
    }

    // --------------------------------- finally 里的断开（Stage 11e / ADR-028：红用例，修复前异常替换返回值）

    @Test
    fun `all-ok delete stays SUCCESS with its counts when the client disconnect fails`() = runTest {
        stubAllOkDelete()
        val transport = IllegalStateException("transport")
        coEvery { client.disconnect() } throws transport

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        // 两端都已删除、进度已是 COMPLETED：断开失败只记日志，返回值与计数不变。
        assertEquals(BothEndsDeleteResult(SyncRunOutcome.SUCCESS, RunCounts(done = 1)), result)
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        assertFalse(publisher.value.isRunning)
        assertEquals(1, publisher.value.completedFiles)
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { videoRepository.deleteMediaRecord(7L) }
        coVerify(exactly = 1) { client.disconnect() }
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.SUCCESS)) }
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `generic handler keeps the carried code and counts when the client disconnect fails`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val transport = IllegalStateException("transport")
        coEvery { client.disconnect() } throws transport

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        // 失败处理器已经完整跑完（FAILED + 原码的快照与历史行已写）：断开失败不替换它的返回值。
        assertEquals(carriedResult(SyncErrorCode.REMOTE_DELETE_FAILED), result)
        assertTerminalFailedProgress()
        verifyFailedHistoryLine(exactly = 1)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, SyncOutcome(SyncOutcome.Status.FAILED, "REMOTE_DELETE_FAILED"))
        }
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `review-coded delete keeps PARTIAL_FAILED and its counts when the client disconnect fails`() = runTest {
        stubAuthorizedDelete()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws
            SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        val transport = IllegalStateException("transport")
        coEvery { client.disconnect() } throws transport

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        val counts = RunCounts(uncertain = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED)
        assertEquals(BothEndsDeleteResult(SyncRunOutcome.PARTIAL_FAILED, counts), result)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
    }

    @Test
    fun `client disconnect failure is logged once without its message`() = runTest {
        stubAllOkDelete()
        val transport = IllegalStateException("transport")
        coEvery { client.disconnect() } throws transport
        mockkStatic(android.util.Log::class)
        try {
            every { android.util.Log.w(any<String>(), any<String>()) } returns 0

            sut.executeDeleteRunLocked(1L, listOf(action))

            // 敏感红线：只有一条 WARN，含操作标签与异常类名，不含异常 message。
            verify(exactly = 1) {
                android.util.Log.w(any<String>(), match<String> { it.startsWith("DELETE_BOTH disconnect failed") })
            }
            verify(exactly = 0) { android.util.Log.w(any<String>(), match<String> { it.contains("transport") }) }
            verify(exactly = 0) { android.util.Log.w(any<String>(), any<String>(), any<Throwable>()) }
        } finally {
            unmockkStatic(android.util.Log::class)
        }
    }

    // --------------------------------- finally 里的断开：取消优先级（回归锁：修复前后都必须通过）

    @Test
    fun `cancellation exception from the client disconnect propagates`() = runTest {
        stubAllOkDelete()
        val cancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws cancellation

        val thrown = executeCapturingEscape()

        // CE-first：断开自身的取消不被 best-effort 吞掉，也不落入通用失败分支。
        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `handler bookkeeping cancellation wins over the client disconnect cancellation`() = runTest {
        stubCatchAllEntry(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val bookkeeping = CancellationException("cancel-bookkeeping")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeeping
        coEvery { client.disconnect() } throws CancellationException("cancel-disconnect")

        val thrown = executeCapturingEscape()

        // 不变量 14：簿记抛出的取消也属于本次运行的取消，收尾断开抛出的取消不得替换它。
        assertSame(bookkeeping, unwrap(checkNotNull(thrown)))
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `success snapshot cancellation wins over the client disconnect cancellation`() = runTest {
        stubAllOkDelete()
        val bookkeeping = CancellationException("cancel-bookkeeping")
        snapshotWriteAlwaysThrows(bookkeeping)
        coEvery { client.disconnect() } throws CancellationException("cancel-disconnect")

        val thrown = executeCapturingEscape()

        assertSame(bookkeeping, unwrap(checkNotNull(thrown)))
        verifyFailedHistoryLine(exactly = 0)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `the fatal entry error keeps precedence over its bookkeeping cancellation and the disconnect cancellation`() =
        runTest {
            val original = LinkageError("boom")
            stubCatchAllEntry(original)
            val bookkeeping = CancellationException("cancel-bookkeeping")
            val disconnect = CancellationException("cancel-disconnect")
            coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeeping
            coEvery { client.disconnect() } throws disconnect

            val thrown = checkNotNull(executeCapturingEscape())

            // 第 10 轮：兜底自己的簿记抛出的任何异常都挂在原 Error 之下，原 Error 胜出。
            assertSame(original, unwrap(thrown))
            assertEquals(listOf<Throwable>(bookkeeping, disconnect), thrown.suppressed.map { unwrap(it) })
        }

    @Test
    fun `run cancellation wins over a client disconnect failure`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        coEvery { client.disconnect() } throws IllegalStateException("transport")

        val thrown = executeCapturingEscape()

        // 原始取消优先：finally 里的断开失败不得遮蔽它，也不得改判成通用失败。
        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
        verifyFailedHistoryLine(exactly = 0)
    }
}

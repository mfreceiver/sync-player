package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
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
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sol 第 9 轮（不变量 14）：删除执行器的收尾断开不得遮蔽正在传播的异常。
 *
 * 正在传播的异常（primary）是本次运行自己的 CancellationException，或簿记 / 失败处理分支抛出的
 * CancellationException / `Error`；`finally` 里 `disconnect()` 再抛的任何异常都让位——挂为 primary 的
 * suppressed 后，primary 原样传播（`Error` 压过一切；没有 `Error` 时先到者优先）。
 * 修复前：
 *  - 两个失败处理分支的 FAILED 进度发布在簿记的 CE 捕获边界之外——发布抛出的取消未被记下，
 *    被断开抛出的取消替换；
 *  - 兜底分支与取消收尾里的簿记抛出 `Error` 时同样没有记下，被断开抛出的取消替换；
 *  - 取消收尾写入自己再抛的取消被直接丢弃（没有挂为原始取消的 suppressed）。
 *
 * 夹具镜像 [SyncDeleteExecutorFailureBookkeepingTest]（那边的夹具是私有的，且那个类已经贴着 detekt
 * `LargeClass` 的上限）。分支入口同那边：循环前的 `connect` 即抛出，此时没有任何删除动作开始。
 * 断言异常同一性（`assertSame`）与 suppressed 数组，不涉及任何用户文案。
 */
class SyncDeleteExecutorInFlightExceptionTest {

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

    /** 执行器绑定给定的进度发布器（用例注入会在终态发布时抛异常的时钟）。 */
    private fun executorWith(publisher: SyncProgressPublisher = SyncProgressPublisher()) = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
        deleteAuthorizations = authorizations,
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

    /**
     * 协程栈恢复可能复制异常（同类型、cause = 原始异常）：穿过 `withContext(NonCancellable)` 的簿记异常到达
     * 生产代码时已是这样一个副本，生产代码挂到 suppressed 里的也是它。两种形态都算「原样传播」，所以逃出的
     * 异常与它的每个 suppressed 都按 cause 链的根节点比对同一性（数量与顺序仍然严格）。
     */
    private fun unwrap(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private fun suppressedOf(thrown: Throwable): List<Throwable> = thrown.suppressed.map { unwrap(it) }

    private fun verifyFailedHistoryLine(exactly: Int) {
        coVerify(exactly = exactly) { syncLogRepository.log("DELETE_BOTH", "", "FAILED", false, null, any()) }
    }

    // ---- FAILED 进度发布抛出的取消（处理器被取消：转换中止，原失败挂在取消之下）

    @Test
    fun `a cancellation raised while the generic handler publishes FAILED outranks the disconnect one`() = runTest {
        val business = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        stubCatchAllEntry(business)
        val publishCancellation = CancellationException("cancel-publish")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf(executorWith(publisherFailingAtTerminalPublish(publishCancellation)))

        assertSame(publishCancellation, thrown)
        // 第 10 轮：取消接任时原业务失败挂在它下面（调用方仍能读原码），其后才是断开的取消。
        assertEquals(listOf<Throwable>(business, disconnectCancellation), suppressedOf(publishCancellation))
        coVerify(exactly = 1) { client.disconnect() }
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `the fatal entry error keeps precedence over publisher and disconnect cancellations`() = runTest {
        val original = LinkageError("boom")
        stubCatchAllEntry(original)
        val publishCancellation = CancellationException("cancel-publish")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith(publisherFailingAtTerminalPublish(publishCancellation))))

        // 第 10 轮（兜底从诊断第一行起受保护）：兜底自己的发布抛出的任何异常都挂在原 Error 之下，原 Error 胜出。
        assertSame(original, unwrap(thrown))
        assertEquals(listOf<Throwable>(publishCancellation, disconnectCancellation), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `an error raised while the generic handler publishes FAILED outranks the disconnect cancellation`() = runTest {
        val business = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        stubCatchAllEntry(business)
        val publishError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf(executorWith(publisherFailingAtTerminalPublish(publishError)))

        assertSame(publishError, thrown)
        // 第 10 轮：后来的 Error 接任时原业务失败挂在它下面，其后才是断开的取消。
        assertEquals(listOf<Throwable>(business, disconnectCancellation), suppressedOf(publishError))
        coVerify(exactly = 1) { client.disconnect() }
        verifyFailedHistoryLine(exactly = 0)
    }

    // ---- 已记下的运行取消优先：其后发布与断开抛出的取消都挂为它的 suppressed（R1）

    @Test
    fun `an already recorded run cancellation outranks the publisher and the disconnect cancellations`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val publishCancellation = CancellationException("cancel-publish")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf(executorWith(publisherFailingAtTerminalPublish(publishCancellation)))

        assertSame(cancellation, unwrap(checkNotNull(thrown)))
        assertEquals(listOf<Throwable>(publishCancellation, disconnectCancellation), suppressedOf(cancellation))
        coVerify(exactly = 1) { client.disconnect() }
    }

    // ---- 簿记抛出 Error（修复前：没有被记下，被断开抛出的取消替换）

    @Test
    fun `the fatal entry error keeps precedence over its bookkeeping and the disconnect cancellation`() = runTest {
        val original = LinkageError("boom")
        stubCatchAllEntry(original)
        val bookkeepingError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeepingError
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        // 第 10 轮：兜底自己的簿记抛出的异常挂在原 Error 之下，原 Error 胜出。
        assertSame(original, unwrap(thrown))
        assertEquals(listOf<Throwable>(bookkeepingError, disconnectCancellation), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `an error raised by the bookkeeping of the generic handler outranks the disconnect cancellation`() = runTest {
        val business = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        stubCatchAllEntry(business)
        val bookkeepingError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeepingError
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        assertSame(bookkeepingError, unwrap(thrown))
        // 第 10 轮：Error 接任时原业务失败挂在它下面，其后才是断开的取消。
        assertEquals(listOf<Throwable>(business, disconnectCancellation), suppressedOf(thrown))
        verifyFailedHistoryLine(exactly = 0)
    }

    @Test
    fun `a success bookkeeping error handled by the fallback does not return with the disconnect cancellation`() =
        runTest {
            stubAllOkDelete()
            val bookkeepingError = OutOfMemoryError("oom-like")
            val disconnectCancellation = CancellationException("cancel-disconnect")
            // 成功快照写入抛 Error：落入 Throwable 兜底分支并转成 FAILED；兜底分支自己的快照写入成功。
            var snapshotWrites = 0
            coEvery { syncRelationRepository.updateLastSync(any(), any()) } answers {
                snapshotWrites++
                if (snapshotWrites == 1) throw bookkeepingError
            }
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = checkNotNull(escapeOf(executorWith()))

            // 兜底分支已把这个 Error 接住（结果已定）：它不再是在传播的异常——断开的取消自己传播（R3），
            // 不带着那个 Error。
            assertSame(disconnectCancellation, thrown)
            assertTrue(thrown.suppressed.isEmpty())
            coVerify(exactly = 2) { syncRelationRepository.updateLastSync(1L, any()) }
        }

    // ---- 取消收尾写入自己再抛异常（修复前：CE 被直接丢弃，Error 被断开的取消替换）

    @Test
    fun `the original run cancellation keeps precedence over a bookkeeping cancellation`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val bookkeepingCancellation = CancellationException("cancel-bookkeeping")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeepingCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        assertSame(cancellation, unwrap(thrown))
        assertEquals(listOf<Throwable>(bookkeepingCancellation), suppressedOf(cancellation))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `the original run cancellation keeps precedence over bookkeeping and disconnect cancellations`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val bookkeepingCancellation = CancellationException("cancel-bookkeeping")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeepingCancellation
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        assertSame(cancellation, unwrap(thrown))
        assertEquals(
            listOf<Throwable>(bookkeepingCancellation, disconnectCancellation), suppressedOf(cancellation)
        )
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `an error raised by the cancellation bookkeeping outranks the run cancellation`() = runTest {
        val cancellation = CancellationException("cancel-run")
        stubCatchAllEntry(cancellation)
        val bookkeepingError = OutOfMemoryError("oom-like")
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws bookkeepingError
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        // R0：Error 压过一切——逃出的是 Error，运行取消与断开取消都挂为它的 suppressed。
        assertSame(bookkeepingError, unwrap(thrown))
        assertEquals(listOf<Throwable>(cancellation, disconnectCancellation), suppressedOf(thrown))
        coVerify(exactly = 1) { client.disconnect() }
    }

    // ---- 回归锁：没有 primary 时断开的取消原样传播（修复前后都必须通过）

    @Test
    fun `a cancellation raised by the disconnect propagates on its own`() = runTest {
        stubAllOkDelete()
        val disconnectCancellation = CancellationException("cancel-disconnect")
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = checkNotNull(escapeOf(executorWith()))

        assertSame(disconnectCancellation, unwrap(thrown))
        assertTrue(suppressedOf(disconnectCancellation).isEmpty())
        coVerify(exactly = 1) { client.disconnect() }
    }

    private companion object {
        /** 时钟的第 2 次读取 = 失败处理分支的终态发布（第 1 次是循环前的 DELETING 起始进度）。 */
        const val TERMINAL_PUBLISH_CLOCK_READ = 2
    }
}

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
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Task 5 迁移测试：[SyncDeleteExecutor]（DELETE_BOTH 路径）从 [SyncEngine] 迁出后的行为等价性。
 *
 * 覆盖 plan 12.2.0 remediation T5-C1（断言点为返回值 + 零删除副作用，不写死 log 参数表）：
 *  - 远端删除异常 → false；
 *  - 本地 + 远端成功 → true。
 */
class SyncDeleteExecutorTest {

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
        ioDispatcher = Dispatchers.Unconfined,
    )

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
        username = "u", password = "p"
    )
    private val action = SyncAction(SyncActionType.DELETE_BOTH, "a.mp4", 10L, 0L)

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        every { storagePaths.toPathUnderBase(any(), any()) } returns "videos/a.mp4"
        val row = ownedRow()
        coEvery { videoRepository.getById(7L) } returns row
        coEvery { videoRepository.getByRelativePathAndRelationId("a.mp4", 1L) } returns row
        coEvery { playbackRepository.getByVideoId(7L) } returns PlaybackRecordEntity(videoItemId = 7L, isTrashed = true)
        authorizations.add(action, DeleteAuthorization(DeleteEndpoint.from(source, "revision", relation), row, "videos/a.mp4", "scan"))
        coEvery { store.delete(7L) } returns true
        coEvery { store.deleteThumb(7L) } returns true
        coEvery { store.checkExistence(7L) } returns MediaExistence.EXISTS
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.EXISTS
    }


    @Test
    fun `remote delete failure counts as FAILED`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))
    }

    @Test
    fun `local and remote success returns true`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit

        assertTrue(sut.executeDeleteLocked(1L, listOf(action)))
    }

    // -------------------------------------------------------------------------
    // BUG-008 — 终态计数保留（计划 §BUG-008.3 #4，注入点 :190 catch-all）
    // -------------------------------------------------------------------------

    @Test
    fun `delete flow catch-all FAILED preserves counters`() = runTest {
        // 注入点：循环前的 connect 即抛异常 → 直接落入 executeDeleteLocked 尾部
        // catch-all 的 FAILED 终态写入。该写入构造 fresh SyncProgress 会把
        // DELETING 相位已发布的 totalFiles 清零，必须改为基于当前值 copy。
        stubBasics()
        coEvery { client.connect(any(), any()) } throws SyncException(
            SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE
        )

        val result = sut.executeDeleteLocked(1L, listOf(action))

        assertFalse(result)
        val p = publisher.value
        assertEquals(SyncPhase.FAILED, p.phase)
        assertEquals("terminal FAILED progress must keep totalFiles from DELETING phase", 1, p.totalFiles)
    }

    // -------------------------------------------------------------------------
    // F02 — 结构化终态协议（SUCCESS / PARTIAL_FAILED / FAILED+码 / CANCELLED）
    // -------------------------------------------------------------------------

    @Test
    fun `delete all ok persists SUCCESS outcome snapshot`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
        }

        assertTrue(sut.executeDeleteLocked(1L, listOf(action)))

        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(any(), any()) }
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.SUCCESS, outcome.status)
        assertNull(outcome.errorCode)
        assertNull(outcome.failedCount)
    }

    @Test
    fun `delete failure before rename persists PARTIAL_FAILED with failedCount`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } coAnswers {
            checkNotNull(kotlinx.coroutines.currentCoroutineContext()[RemoteDeleteAttempt]).renameMayHaveRun = false
            throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        }
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
        }

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        val p = publisher.value
        assertEquals(SyncPhase.PARTIAL_FAILED, p.phase)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.status)
        assertEquals(1, outcome.failedCount)
    }

    @Test
    fun `delete catch-all persists FAILED with the sync error code`() = runTest {
        stubBasics()
        coEvery { client.connect(any(), any()) } throws SyncException(
            SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE
        )
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
        }

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.FAILED, outcome.status)
        assertEquals("REMOTE_DELETE_FAILED", outcome.errorCode)
    }

    @Test
    fun `delete cancellation records CANCELLED and propagates CancellationException`() = runTest {
        stubBasics()
        coEvery { client.connect(any(), any()) } throws CancellationException("cancelled")
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
        }

        var caught: Throwable? = null
        try {
            sut.executeDeleteLocked(1L, listOf(action))
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("cancellation must propagate", caught is CancellationException)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.CANCELLED, outcome.status)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
    }

    // -------------------------------------------------------------------------
    // 取消收尾三态：CANCELLED 收尾写入（单条 UPDATE）自身的任何结果——成功 /
    // 普通异常 / 再抛新 CE——都不得替换/遮蔽原始 CancellationException（红线 3）。
    // -------------------------------------------------------------------------

    /** 取消收尾三态测试的运行结果（含原始 CE 实例，用于同一性断言）。 */
    private class CancelledRun(
        val originalCe: CancellationException,
        val caught: Throwable?,
        val outcomes: List<SyncOutcome>,
    )

    /** connect 即抛原始 CE；CANCELLED 收尾写入（updateLastSync）行为由 [finalizationWrite] 注入。 */
    private suspend fun runCancelledDelete(
        finalizationWrite: suspend () -> Unit
    ): CancelledRun {
        stubBasics()
        val originalCe = CancellationException("original-cancel")
        coEvery { client.connect(any(), any()) } throws originalCe
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
            finalizationWrite()
        }

        var caught: Throwable? = null
        try {
            sut.executeDeleteLocked(1L, listOf(action))
        } catch (t: Throwable) {
            caught = t
        }
        return CancelledRun(originalCe, caught, outcomes)
    }

    @Test
    fun `cancelled finalization write success propagates the original CancellationException`() = runTest {
        val run = runCancelledDelete { }

        assertTrue("cancellation must propagate", run.caught is CancellationException)
        assertSame(
            "must propagate the ORIGINAL cancellation instance",
            run.originalCe, run.caught
        )
        assertEquals(SyncOutcome.Status.CANCELLED, run.outcomes.single().status)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
    }

    @Test
    fun `cancelled finalization write ordinary failure still propagates the original CancellationException`() = runTest {
        val run = runCancelledDelete { throw RuntimeException("finalization write boom") }

        assertTrue(run.caught is CancellationException)
        assertSame("finalization write failure must not replace the original cancellation", run.originalCe, run.caught)
        assertEquals(SyncOutcome.Status.CANCELLED, run.outcomes.single().status)
    }

    @Test
    fun `cancelled finalization write new CancellationException cannot replace the original`() = runTest {
        val run = runCancelledDelete { throw CancellationException("finalization write itself cancelled") }

        assertTrue(run.caught is CancellationException)
        assertSame(
            "new CE thrown by the finalization write must NOT replace the original cancellation",
            run.originalCe, run.caught
        )
        assertEquals(SyncOutcome.Status.CANCELLED, run.outcomes.single().status)
    }

    // -------------------------------------------------------------------------
    // BUG-001 — DELETE_BOTH remote-first（计划 §BUG-001.3）
    // 远端未 ack 前不动本地：防「行已删 + 远端仍在」被下次 dryRun 复活为 DOWNLOAD。
    // -------------------------------------------------------------------------

    /** 既有行（既有删除路径放行，走到 local/remote 删除）。 */
    private fun ownedRow() = VideoItemEntity(id = 7, syncRelationId = 1L, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

    @Test
    fun `remote delete failure preserves local row, ciphertext and playback record`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        // 远端失败 → 本地状态必须原样保留（行/密文/缩略图/播放记录）
        coVerify(exactly = 0) { store.delete(any()) }
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
        coVerify(exactly = 0) { playbackRepository.deleteByVideoId(any()) }
    }

    @Test
    fun `restored missing or replaced local row skips remote deletion`() = runTest {
        stubBasics()
        coEvery { playbackRepository.getByVideoId(7L) } returns PlaybackRecordEntity(videoItemId = 7L, isTrashed = false)
        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        stubBasics()
        coEvery { videoRepository.getByRelativePathAndRelationId("a.mp4", 1L) } returns null
        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        stubBasics()
        coEvery { videoRepository.getByRelativePathAndRelationId("a.mp4", 1L) } returns ownedRow().copy(id = 8L)
        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        coVerify(exactly = 0) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
    }

    @Test
    fun `equal action from a different preview has no delete authorization`() = runTest {
        stubBasics()
        assertFalse(sut.executeDeleteLocked(1L, listOf(action.copy())))
        coVerify(exactly = 0) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `remote ack precedes local deletion`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        coEvery { store.delete(7L) } returns true
        coEvery { store.deleteThumb(7L) } returns true

        assertTrue(sut.executeDeleteLocked(1L, listOf(action)))

        // remote-first 语义：远端 ack 必须先于任何本地删除副作用
        coVerifyOrder {
            client.quarantineAndDelete(any(), any(), any(), any(), any())
            store.delete(7L)
        }
    }

    @Test
    fun `remote success with local delete failure keeps row for mirror DELETE_LOCAL self-heal`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        // 本地密文删不掉（delete false + checkExistence EXISTS → mediaGone=false）
        coEvery { store.delete(7L) } returns false
        coEvery { store.checkExistence(7L) } returns MediaExistence.EXISTS

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        // 行必须保留：下次镜像 dryRun 会推导 DELETE_LOCAL 自愈；远端已删过恰一次
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
    }

    @Test
    fun `local delete probe returns IO_ERROR preserves row and playback record`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        coEvery { store.delete(7L) } returns false
        coEvery { store.checkExistence(7L) } returns MediaExistence.IO_ERROR("AccessDeniedException")

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        // Fail-closed 红线：探测失败绝不可视为文件不存在，必须保留行与播放记录
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
        coVerify(exactly = 0) { playbackRepository.deleteByVideoId(any()) }
    }

    @Test
    fun `local delete probe returns NOT_FOUND treats as deleted and cleans up row`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        coEvery { store.delete(7L) } returns false
        coEvery { store.checkExistence(7L) } returns MediaExistence.NOT_FOUND
        coEvery { store.deleteThumb(7L) } returns true

        assertTrue(sut.executeDeleteLocked(1L, listOf(action)))

        // 严格确认文件已不在（NOT_FOUND）时视为成功，清理行与播放记录
        coVerify(exactly = 1) { videoRepository.deleteMediaRecord(7L) }
    }

    @Test
    fun `local thumb delete probe returns IO_ERROR preserves row and playback record`() = runTest {
        stubBasics()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        coEvery { store.delete(7L) } returns true
        coEvery { store.deleteThumb(7L) } returns false
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.IO_ERROR("FileSystemException")

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        // 缩略图探测失败同样保护：不得擦除行与播放记录
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
        coVerify(exactly = 0) { playbackRepository.deleteByVideoId(any()) }
    }

    @Test
    fun `executeDeleteWithMissingSourceResetsRunningProgress`() = runTest {
        stubBasics()
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns null
        val outcomes = mutableListOf<SyncOutcome>()
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg(1))
        }

        assertFalse(sut.executeDeleteLocked(1L, listOf(action)))

        val p = publisher.value
        assertFalse(p.isRunning)
        assertEquals(SyncPhase.FAILED, p.phase)
        assertEquals(1, p.totalFiles)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.FAILED, outcome.status)
        assertEquals(SyncErrorCode.DATABASE_ERROR.name, outcome.errorCode)
        verify(exactly = 0) { clientFactory.create(any()) }
    }

    // -------------------------------------------------------------------------
    // M8 — fail-closed：存在性探测「不确定」（IO_ERROR / 抛异常）一律保留行与播放记录
    //（红线 6：探测失败绝不可按「猜测不存在」删除）。只有 NOT_FOUND 才算确认不存在。
    // 断言点：SyncRunOutcome / RunCounts / SyncOutcome 终态 + 各删除入口调用次数为 0。
    // -------------------------------------------------------------------------

    private fun stubRemoteAcked() {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
    }

    /** 捕获 updateLastSync 写入的结构化终态。 */
    private fun captureOutcomes(): MutableList<SyncOutcome> = mutableListOf<SyncOutcome>().also { outcomes ->
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            outcomes.add(arg<SyncOutcome>(1))
        }
    }

    /** 所有会擦除 DB 行的入口都必须是 0 次（按 id / 按 路径+关系 / 连带播放记录）。 */
    private fun verifyRowKept() {
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
        coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        coVerify(exactly = 0) { videoRepository.deleteByRelativePathAndRelationId(any(), any()) }
        coVerify(exactly = 0) { playbackRepository.deleteByVideoId(any()) }
    }

    private fun verifyLocalFilesUntouched() {
        coVerify(exactly = 0) { store.delete(any()) }
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
    }

    /** 本地 fail-closed 的统一终态：PARTIAL_FAILED、failed=1（非 uncertain）、无复审码、行保留。 */
    private fun assertLocalFailClosed(result: BothEndsDeleteResult, outcomes: List<SyncOutcome>) {
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(failed = 1), result.counts)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.status)
        assertNull(outcome.errorCode)
        assertEquals(1, outcome.failedCount)
        val p = publisher.value
        assertEquals(SyncPhase.PARTIAL_FAILED, p.phase)
        assertFalse(p.isRunning)
        assertEquals(1, p.totalFiles)
        assertEquals(0, p.completedFiles)
        assertEquals(1, p.failedFiles)
        assertEquals(0, p.uncertainFiles)
        assertNull(p.remoteDeleteReviewCode)
        verifyRowKept()
    }

    @Test
    fun `local existence probe returning IO_ERROR keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.checkExistence(7L) } returns MediaExistence.IO_ERROR("EACCES")
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        // 探测不确定 = 一次文件删除都不尝试
        verifyLocalFilesUntouched()
    }

    @Test
    fun `local existence probe throwing keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.checkExistence(7L) } throws IOException("probe boom")
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        verifyLocalFilesUntouched()
    }

    @Test
    fun `local media delete throwing keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.delete(7L) } throws IOException("delete boom")
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        // 媒体删除结果不确定：不得继续碰缩略图
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
    }

    @Test
    fun `local recheck after failed delete throwing keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.delete(7L) } returns false
        // 首探 EXISTS → 确实走到删除 → 删除返回 false 后的复查才抛异常（真正的复查路径）。
        val recheckFailure = IOException("recheck boom")
        coEvery { store.checkExistence(7L) } returns MediaExistence.EXISTS andThenThrows recheckFailure
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        // 删除确实尝试过一次；结果不确定 ⇒ 不得继续碰缩略图。
        coVerify(exactly = 1) { store.delete(7L) }
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
    }

    @Test
    fun `thumb existence probe returning IO_ERROR keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.IO_ERROR("EIO")
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        coVerify(exactly = 1) { store.delete(7L) }
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
    }

    @Test
    fun `thumb existence probe throwing keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.checkThumbExistence(7L) } throws IOException("thumb probe boom")
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
    }

    @Test
    fun `thumb recheck after failed delete throwing keeps row and playback record`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.deleteThumb(7L) } returns false
        // 媒体删除成功；缩略图首探 EXISTS → 删除返回 false 后的复查才抛异常（真正的复查路径）。
        val recheckFailure = IOException("thumb recheck boom")
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.EXISTS andThenThrows recheckFailure
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        assertLocalFailClosed(result, outcomes)
        // 媒体与缩略图的删除都确实尝试过各一次。
        coVerify(exactly = 1) { store.delete(7L) }
        coVerify(exactly = 1) { store.deleteThumb(7L) }
    }

    @Test
    fun `thumb existence probe NOT_FOUND skips thumb delete and still removes the row`() = runTest {
        stubBasics()
        stubRemoteAcked()
        coEvery { store.checkThumbExistence(7L) } returns MediaExistence.NOT_FOUND
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action))

        // 只有 NOT_FOUND（确认不存在）才允许跳过缩略图删除并清行
        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 1), result.counts)
        assertEquals(SyncOutcome.Status.SUCCESS, outcomes.single().status)
        coVerify(exactly = 0) { store.deleteThumb(any<Long>()) }
        coVerify(exactly = 1) { videoRepository.deleteMediaRecord(7L) }
        assertEquals(SyncPhase.COMPLETED, publisher.value.phase)
    }

    // -------------------------------------------------------------------------
    // M8 — 远端终态不确定（隔离区 rename 可能已执行）：计入 uncertain 而非 failed，
    // 停止本轮（后续动作 notStarted）、带 REMOTE_DELETE_FAILED 复审码、failedCount 留空
    //（不用 0 伪造），本地一律不动。rename 确认未执行的失败才是普通 failed（可继续）。
    // -------------------------------------------------------------------------

    /** 隔离区 rename 可能已执行（默认）的远端失败。 */
    private fun remoteFailure(e: Exception) {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws e
    }

    /** 传输层明确报告「rename 未执行」的远端失败。 */
    private fun remoteFailureBeforeRename(e: Exception) {
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } coAnswers {
            checkNotNull(kotlinx.coroutines.currentCoroutineContext()[RemoteDeleteAttempt]).renameMayHaveRun = false
            throw e
        }
    }

    private fun assertRemoteUncertain(result: BothEndsDeleteResult, outcome: SyncOutcome) {
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(uncertain = 1, notStarted = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED), result.counts)
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.status)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED.name, outcome.errorCode)
        assertNull("remote end state unknown ⇒ failedCount must stay null", outcome.failedCount)
        val p = publisher.value
        assertEquals(SyncPhase.PARTIAL_FAILED, p.phase)
        assertEquals(2, p.totalFiles)
        assertEquals(0, p.completedFiles)
        assertEquals(0, p.failedFiles)
        assertEquals(1, p.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, p.remoteDeleteReviewCode)
        // 不重试、不继续第二条；本地零副作用。
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        verifyLocalFilesUntouched()
        verifyRowKept()
    }

    @Test
    fun `remote delete failure that may have renamed is uncertain and stops the run`() = runTest {
        stubBasics()
        remoteFailure(SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE))
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action, action.copy(relativePath = "b.mp4")))

        assertRemoteUncertain(result, outcomes.single())
    }

    /** 每个 @Test 用全新 mock 实例，精确计数不被上一轮迭代污染。 */
    private suspend fun TestScope.checkTransientUncertain(e: Exception) {
        stubBasics()
        remoteFailure(e)
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action, action.copy(relativePath = "b.mp4")))

        assertRemoteUncertain(result, outcomes.single())
    }

    @Test
    fun `transient IOException that may have renamed is uncertain not a plain failure`() = runTest {
        checkTransientUncertain(IOException("connection reset"))
    }

    @Test
    fun `timeout that may have renamed is uncertain not a plain failure`() = runTest {
        checkTransientUncertain(SyncException(SyncErrorCode.TIMEOUT, SyncOperation.DELETE))
    }

    @Test
    fun `network unavailable that may have renamed is uncertain not a plain failure`() = runTest {
        checkTransientUncertain(SyncException(SyncErrorCode.NETWORK_UNAVAILABLE, SyncOperation.DELETE))
    }

    @Test
    fun `transient transport failure before quarantine rename is a plain failure and the run continues`() = runTest {
        stubBasics()
        remoteFailureBeforeRename(SyncException(SyncErrorCode.TIMEOUT, SyncOperation.DELETE))
        val outcomes = captureOutcomes()
        // 第二条未授权 → 同样失败，但证明循环没有被第一条打断（notStarted = 0）
        val second = action.copy(relativePath = "b.mp4")

        val result = sut.executeDeleteRunLocked(1L, listOf(action, second))

        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(failed = 2), result.counts)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.status)
        assertNull(outcome.errorCode)
        assertEquals(2, outcome.failedCount)
        val p = publisher.value
        assertEquals(SyncPhase.PARTIAL_FAILED, p.phase)
        assertEquals(2, p.failedFiles)
        assertEquals(0, p.uncertainFiles)
        assertNull(p.remoteDeleteReviewCode)
        verifyRowKept()
    }

    @Test
    fun `quarantine review blocked is a plain failure that stops the run with its review code`() = runTest {
        stubBasics()
        remoteFailureBeforeRename(SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE))
        val outcomes = captureOutcomes()

        val result = sut.executeDeleteRunLocked(1L, listOf(action, action.copy(relativePath = "b.mp4")))

        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(RunCounts(failed = 1, notStarted = 1, code = SyncErrorCode.SCAN_QUARANTINE_BLOCKED), result.counts)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.status)
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED.name, outcome.errorCode)
        assertEquals(1, outcome.failedCount)
        val p = publisher.value
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, p.remoteDeleteReviewCode)
        assertEquals(0, p.uncertainFiles)
        assertEquals(1, p.failedFiles)
        coVerify(exactly = 1) { client.quarantineAndDelete(any(), any(), any(), any(), any()) }
        verifyRowKept()
    }

    @Test
    fun `cancellation that may have renamed records CANCELLED with remote review code`() = runTest {
        stubBasics()
        remoteFailure(CancellationException("cancel mid delete"))
        val outcomes = captureOutcomes()

        val caught = runCatching { sut.executeDeleteRunLocked(1L, listOf(action)) }.exceptionOrNull()

        assertTrue(caught is CancellationException)
        val outcome = outcomes.single()
        assertEquals(SyncOutcome.Status.CANCELLED, outcome.status)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED.name, outcome.errorCode)
        val p = publisher.value
        assertEquals(SyncPhase.CANCELLED, p.phase)
        assertFalse(p.isRunning)
        assertEquals(1, p.totalFiles)
        assertEquals(0, p.failedFiles)
        assertEquals(1, p.uncertainFiles)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, p.remoteDeleteReviewCode)
        verifyLocalFilesUntouched()
        verifyRowKept()
    }

    @Test
    fun `cancellation before quarantine rename records CANCELLED without review code`() = runTest {
        stubBasics()
        remoteFailureBeforeRename(CancellationException("cancel before rename"))
        val outcomes = captureOutcomes()

        val caught = runCatching { sut.executeDeleteRunLocked(1L, listOf(action)) }.exceptionOrNull()

        assertTrue(caught is CancellationException)
        assertNull(outcomes.single().errorCode)
        assertEquals(SyncOutcome.Status.CANCELLED, outcomes.single().status)
        val p = publisher.value
        assertEquals(SyncPhase.CANCELLED, p.phase)
        assertEquals(0, p.uncertainFiles)
        assertNull(p.remoteDeleteReviewCode)
        verifyRowKept()
    }
}

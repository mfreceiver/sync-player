package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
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
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.spyk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sol10 批次 1：扫描器三个入口的收尾统一经共用收尾边界（`CleanupBoundary`）——逃出整个入口的异常，
 * 就是该次扫描失败之后继续传播的那一个（设计稿《astra-cleanup》两张衔接表；ADR-031）。
 *
 * 本类只钉入口处的选择结果与副作用，不测合流算法本身（见 `CleanupBoundary*Test`）：
 *  - **处理失败时又失败**：FAILED 相位发布抛普通异常、随后收尾断开再抛 ⇒ 逃出的仍是扫描体的
 *    `SyncException`（带原错误码），之后的异常按先后挂为它的 suppressed；
 *  - **成功之后的取消 / Error**：回收站清理计划扫描的主体已经登记了授权，收尾断开抛出取消
 *    或主体自己抛出 Error ⇒ 该异常原样逃出，且本次登记的授权全部回收（一次性动作不残留）；
 *  - 回收回授权发生在任何可能失败的失败处理（FAILED 发布）之前；
 *  - 末尾一组钉子锁定重写前后都不变的既有契约（缺源早退、完整扫描的返回值、E8 两计划为空）。
 *
 * 夹具镜像 [SyncRemoteScannerTest] 的私有夹具（那边的夹具是私有的，且那个类已经贴着 detekt
 * `LargeClass` 的上限）。断言异常同一性、suppressed 数组与授权的有效性，不涉及任何用户文案。
 */
class SyncRemoteScannerCleanupTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val client = mockk<RemoteFileClient>(relaxed = true)
    private val storagePaths = mockk<StoragePaths>()
    private val context = mockk<android.content.Context>(relaxed = true)

    /** 授权仓库用 spy：授权按实例身份登记，只能经登记时的同一实例查询它是否仍然有效。 */
    private val authorizations = spyk(DeleteAuthorizations())

    /** 回收站清理计划扫描登记授权时用的动作实例（扫描一开始就失败时为空）。 */
    private val addedActions = mutableListOf<SyncAction>()

    init {
        every { authorizations.add(any(), any()) } answers {
            addedActions += firstArg<SyncAction>()
            callOriginal()
        }
    }

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SFTP, host = "h", port = 22,
        username = "u", password = "p"
    )

    private val scanFailure = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
    private val publishFailure = IllegalStateException("publish")
    private val disconnectCancellation = CancellationException("disconnect-ce")

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        every { storagePaths.toLocalRelativePath("videos", any()) } answers { secondArg() }
        every { storagePaths.toPathUnderBase(any(), any()) } answers { secondArg() }
    }

    private fun remote(p: String, size: Long, mtime: Long) = RemoteFile(
        path = p, name = p.substringAfterLast('/'), isDirectory = false, size = size, lastModified = mtime
    )

    /** 带真实主键的本地行（A7 probe 以 local.id 定位 final，mock localItem 无 id 不可用）。 */
    private fun localRow(p: String, size: Long, mtime: Long? = 5_000L, id: Long) = VideoItemEntity(
        id = id,
        syncRelationId = 1L,
        relativePath = p,
        fileName = p.substringAfterLast('/'),
        fileSize = size,
        remoteModifiedTime = mtime
    )

    /** 远端 A（已同步）/ B（新）+ 本地 A / C（远端已无）：两个计划都非空。 */
    private fun stubPlannedPair() {
        stubBasics()
        coEvery { client.listFiles("/remote") } returns listOf(
            remote("A.mp4", 1L, 5_000L), remote("B.mp4", 2L, 6_000L)
        )
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("A.mp4", 1L, id = 42L), localRow("C.mp4", 3L, id = 43L)
        )
    }

    /** 回收站里一条已同步记录，远端同名文件版本一致 → DELETE_BOTH 候选。 */
    private fun stubTrashCandidate() {
        stubBasics()
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        coEvery { client.listFiles("/remote") } returns listOf(remote("a.mp4", 10L, 5_000L))
        coEvery { playbackRepository.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L))
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("a.mp4", 10L, id = 7L)
        )
    }

    private fun stubRootScan() {
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        coEvery { client.listFiles("/remote") } returns emptyList()
    }

    private fun rootScope() = PlanScope(
        DeleteEndpoint.from(source, "revision", relation),
        relationCreatedAt = 0L,
        defaultVolume = SyncVolumeTarget.INTERNAL,
        defaultDataset = null,
    )

    /** 显式注入探针与授权仓库的扫描器（生产接线后 SyncEngine 传入 store 背景实现）。 */
    private fun scanner(publisher: SyncProgressPublisher) = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        MediaFinalProbe { _, _ -> MediaProbeState.VALID }, null, null, authorizations
    )

    /** 进度发布替身：只有 [phase] 的写入抛出 [failure]，其余相位照常。 */
    private fun publisherFailingOn(phase: SyncPhase, failure: Throwable): SyncProgressPublisher =
        mockk<SyncProgressPublisher>().also { publisher ->
            every { publisher.value = any() } just runs
            every { publisher.value = match<SyncProgress> { it.phase == phase } } throws failure
        }

    /** 回收站清理计划扫描登记的授权在入口收尾之后是否仍然有效（有效则顺手回收）。 */
    private fun survivingAuthorization(): DeleteAuthorization? =
        addedActions.lastOrNull()?.let { authorizations.consume(it) }

    private suspend fun escapeOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    private fun suppressedOf(thrown: Throwable): List<Throwable> = thrown.suppressed.toList()

    // ---- 处理失败时又失败：FAILED 相位发布抛普通异常。修复前：断开成功时逃出的是发布异常
    // （扫描错误码丢失）；断开抛取消时逃出的只有取消（发布异常也丢失）。

    @Test
    fun `a dry run keeps its scan error code when failure publishing fails and the disconnect succeeds`() = runTest {
        stubPlannedPair()
        coEvery { client.listFiles(any()) } throws scanFailure

        val thrown = escapeOf {
            scanner(publisherFailingOn(SyncPhase.FAILED, publishFailure)).dryRunLocked(1L)
        }

        assertSame(scanFailure, thrown)
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, scanFailure.code)
        assertEquals(listOf(publishFailure), suppressedOf(scanFailure))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a dry run keeps its error code when failure publishing fails and the disconnect is cancelled`() = runTest {
        stubPlannedPair()
        coEvery { client.listFiles(any()) } throws scanFailure
        coEvery { client.disconnect() } throws disconnectCancellation

        val thrown = escapeOf {
            scanner(publisherFailingOn(SyncPhase.FAILED, publishFailure)).dryRunLocked(1L)
        }

        assertSame(scanFailure, thrown)
        assertEquals(listOf(publishFailure, disconnectCancellation), suppressedOf(scanFailure))
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a delete review keeps its error code when failure publishing fails and the disconnect succeeds`() = runTest {
        stubTrashCandidate()
        coEvery { client.listFiles(any()) } throws scanFailure

        val thrown = escapeOf {
            scanner(publisherFailingOn(SyncPhase.FAILED, publishFailure)).dryRunLocked(1L)
        }

        assertSame(scanFailure, thrown)
        assertEquals(listOf(publishFailure), suppressedOf(scanFailure))
        assertNull(survivingAuthorization())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a delete review keeps its scan error code when failure publishing fails and the disconnect is cancelled`() =
        runTest {
            stubTrashCandidate()
            coEvery { client.listFiles(any()) } throws scanFailure
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = escapeOf {
                scanner(publisherFailingOn(SyncPhase.FAILED, publishFailure)).dryRunLocked(1L)
            }

            assertSame(scanFailure, thrown)
            assertEquals(listOf(publishFailure, disconnectCancellation), suppressedOf(scanFailure))
            assertNull(survivingAuthorization())
            coVerify(exactly = 1) { client.disconnect() }
        }

    // ---- 成功之后的取消 / Error：修复前这两条路径从不回收授权（一次性动作残留到下一次扫描）。

    @Test
    fun `a delete review revokes its authorizations when the disconnect is cancelled after a complete scan`() =
        runTest {
            stubTrashCandidate()
            coEvery { client.disconnect() } throws disconnectCancellation

            val thrown = escapeOf { scanner(SyncProgressPublisher()).dryRunLocked(1L) }

            assertSame(disconnectCancellation, thrown)
            assertNull(survivingAuthorization())
        }

    @Test
    fun `a delete review revokes its authorizations when its body raises an error`() = runTest {
        stubTrashCandidate()
        val error = OutOfMemoryError("oom-like")

        val thrown = escapeOf {
            scanner(publisherFailingOn(SyncPhase.CONFIRMING, error)).dryRunLocked(1L)
        }

        assertSame(error, thrown)
        assertNull(survivingAuthorization())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a cancelled delete review revokes its authorizations`() = runTest {
        stubTrashCandidate()
        val cancellation = CancellationException("stop")

        val thrown = escapeOf {
            scanner(publisherFailingOn(SyncPhase.CONFIRMING, cancellation)).dryRunLocked(1L)
        }

        assertSame(cancellation, thrown)
        assertNull(survivingAuthorization())
    }

    // ---- 顺序：回收授权先于任何可能失败的失败处理。修复前：FAILED 发布先于 clear，
    // 发布一抛，这次登记的授权就留在了仓库里。

    @Test
    fun `a delete review revokes its authorizations before publishing failure`() = runTest {
        stubTrashCandidate()
        // 主体在登记授权之后才失败（CONFIRMING 发布抛出扫描异常），失败处理才有授权可回收。
        val liveAtPublish = mutableListOf<DeleteAuthorization?>()
        val publisher = mockk<SyncProgressPublisher>()
        every { publisher.value = any() } just runs
        every { publisher.value = match<SyncProgress> { it.phase == SyncPhase.CONFIRMING } } throws scanFailure
        every { publisher.value = match<SyncProgress> { it.phase == SyncPhase.FAILED } } answers {
            liveAtPublish += authorizations.consume(addedActions.single())
            throw publishFailure
        }

        val thrown = escapeOf { scanner(publisher).dryRunLocked(1L) }

        assertEquals(1, addedActions.size)
        assertEquals(listOf<DeleteAuthorization?>(null), liveAtPublish)
        assertSame(scanFailure, thrown)
        assertEquals(listOf(publishFailure), suppressedOf(scanFailure))
    }

    // ---- 钉子：重写前后都必须成立的既有契约。

    @Test
    fun `a dry run without a source returns empty plans without connecting`() = runTest {
        stubBasics()
        coEvery { syncSourceRepository.getById(10L) } returns null

        val result = scanner(SyncProgressPublisher()).dryRunLocked(1L)

        assertEquals(DryRunResult(emptyList(), emptyList()), result)
        coVerify(exactly = 0) { client.disconnect() }
    }

    @Test
    fun `a complete dry run returns both plans and disconnects once`() = runTest {
        stubPlannedPair()

        val result = scanner(SyncProgressPublisher()).dryRunLocked(1L)

        assertEquals(listOf(SyncActionType.DOWNLOAD), result.toDownload.map { it.type })
        assertEquals(listOf("B.mp4"), result.toDownload.map { it.relativePath })
        assertEquals(listOf(SyncActionType.DELETE_LOCAL), result.toDelete.map { it.type })
        assertEquals(listOf("C.mp4"), result.toDelete.map { it.relativePath })
        assertNull(result.error)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a dry run clears both plans when the confirming publish fails`() = runTest {
        stubPlannedPair()

        val result = scanner(publisherFailingOn(SyncPhase.CONFIRMING, scanFailure)).dryRunLocked(1L)

        assertEquals(DryRunResult(emptyList(), emptyList(), scanFailure), result)
        coVerify(exactly = 1) { syncLogRepository.log("SCAN", "", "FAILED", true, any(), any()) }
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a complete delete review keeps its authorization and disconnects once`() = runTest {
        stubTrashCandidate()

        val result = scanner(SyncProgressPublisher()).dryRunLocked(1L)

        assertEquals(listOf(SyncActionType.DELETE_BOTH), result.toDeleteBoth.map { it.type })
        assertEquals(listOf("a.mp4"), result.toDeleteBoth.map { it.relativePath })
        assertNull(result.error)
        assertNotNull(survivingAuthorization())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `a failed delete review revokes its authorization and keeps its error code`() = runTest {
        stubTrashCandidate()
        coEvery { client.listFiles(any()) } throws scanFailure

        val result = scanner(SyncProgressPublisher()).dryRunLocked(1L)

        assertEquals(DryRunResult(emptyList(), emptyList(), scanFailure, emptyList()), result)
        assertNull(survivingAuthorization())
    }

    @Test
    fun `E8 clears all three plans and authorizations when DELETE_BOTH candidate final probe returns IO_ERROR`() =
        runTest {
            stubBasics()
            coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
            coEvery { client.listFiles("/remote") } returns listOf(
                remote("a.mp4", 10L, 5_000L),
                remote("b.mp4", 20L, 6_000L),
                remote("c.mp4", 30L, 7_000L),
            )
            coEvery { playbackRepository.getTrashed() } returns listOf(
                PlaybackRecordEntity(videoItemId = 7L),
                PlaybackRecordEntity(videoItemId = 8L),
            )
            coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
                localRow("a.mp4", 10L, id = 7L),
                localRow("c.mp4", 30L, mtime = 7_000L, id = 8L),
                localRow("stale.mp4", 5L, id = 9L),
            )
            val publisher = SyncProgressPublisher()
            val probeScanner = SyncRemoteScanner(
                syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
                syncLogRepository, clientFactory, storagePaths, context, publisher,
                MediaFinalProbe { id, _ -> if (id == 8L) MediaProbeState.IO_ERROR else MediaProbeState.VALID },
                null, null, authorizations,
            )

            val result = probeScanner.dryRunLocked(1L)

            assertEquals(SyncErrorCode.STORAGE_ERROR, result.error?.code)
            assertEquals(SyncOperation.SCAN, result.error?.operation)
            assertTrue(result.toDownload.isEmpty())
            assertTrue(result.toDelete.isEmpty())
            assertTrue(result.toDeleteBoth.isEmpty())
            assertEquals(SyncPhase.FAILED, publisher.value.phase)
            assertEquals(1, addedActions.size)
            assertNull(survivingAuthorization())
        }

    @Test
    fun `real path mapping with local MISSING produces all three disjoint action groups`() = runTest {
        val realPaths = StoragePaths(mockk(relaxed = true))
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        coEvery { client.listFiles("/remote") } returns listOf(
            remote("A.mp4", 10L, 5_000L),
            remote("C.mp4", 30L, 7_000L),
        )
        coEvery { playbackRepository.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L))
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("videos/A.mp4", 10L, mtime = 5_000L, id = 7L),
            localRow("videos/B.mp4", 20L, mtime = 6_000L, id = 8L),
        )
        val realScanner = SyncRemoteScanner(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, clientFactory, realPaths, context, SyncProgressPublisher(),
            MediaFinalProbe { _, _ -> MediaProbeState.MISSING }, null, null, authorizations,
        )

        val result = realScanner.dryRunLocked(1L)

        assertNull(result.error)
        assertEquals(listOf("videos/A.mp4"), result.toDeleteBoth.map { it.relativePath })
        assertEquals(listOf(SyncActionType.DELETE_BOTH), result.toDeleteBoth.map { it.type })
        assertEquals(listOf("videos/B.mp4"), result.toDelete.map { it.relativePath })
        assertEquals(listOf(SyncActionType.DELETE_LOCAL), result.toDelete.map { it.type })
        assertEquals(listOf("C.mp4"), result.toDownload.map { it.relativePath })
        assertEquals(listOf(SyncActionType.DOWNLOAD), result.toDownload.map { it.type })
        val mappedTargets = buildList {
            result.toDownload.forEach { add(realPaths.toLocalRelativePath(relation.localBasePath, it.relativePath)) }
            result.toDelete.forEach { add(it.relativePath) }
            result.toDeleteBoth.forEach { add(it.relativePath) }
        }
        assertEquals(setOf("videos/A.mp4", "videos/B.mp4", "videos/C.mp4"), mappedTargets.toSet())
        assertEquals(3, mappedTargets.size)
    }

    @Test
    fun `E8 clears all three enqueued plans and authorizations before publishing FAILED`() = runTest {
        val realPaths = StoragePaths(mockk(relaxed = true))
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        coEvery { client.listFiles("/remote") } returns listOf(
            remote("A.mp4", 10L, 5_000L),
            remote("C.mp4", 30L, 7_000L),
        )
        coEvery { playbackRepository.getTrashed() } returns listOf(PlaybackRecordEntity(videoItemId = 7L))
        coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(
            localRow("videos/A.mp4", 10L, mtime = 5_000L, id = 7L),
            localRow("videos/B.mp4", 20L, mtime = 6_000L, id = 8L),
        )
        val flushedActions = mutableListOf<String>()
        coEvery { syncLogRepository.logAll(any()) } coAnswers {
            flushedActions += firstArg<List<SyncLogEntity>>().map { entry -> entry.action }
            throw IOException("audit-batch-write-failed")
        }
        var failedPublished = false
        var authClearedBeforeFailed = false
        val publisher = mockk<SyncProgressPublisher>()
        every { publisher.value = any() } answers {
            if (firstArg<SyncProgress>().phase == SyncPhase.FAILED) {
                failedPublished = true
                authClearedBeforeFailed = survivingAuthorization() == null
            }
        }
        val realScanner = SyncRemoteScanner(
            syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
            syncLogRepository, clientFactory, realPaths, context, publisher,
            MediaFinalProbe { _, _ -> MediaProbeState.VALID }, null, null, authorizations,
        )

        val result = realScanner.dryRunLocked(1L)

        assertEquals(setOf("DELETE_BOTH", "DOWNLOAD", "DELETE_LOCAL"), flushedActions.toSet())
        assertEquals(1, addedActions.size)
        assertTrue(failedPublished)
        assertTrue(authClearedBeforeFailed)
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, result.error?.code)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
        assertTrue(result.toDeleteBoth.isEmpty())
        assertNull(survivingAuthorization())
    }

    @Test
    fun `inactive coroutine after disconnect revokes authorization without delivering plan`() = runTest {
        stubTrashCandidate()
        coEvery { client.disconnect() } coAnswers {
            currentCoroutineContext().cancel(CancellationException("cancelled-during-disconnect"))
        }

        val thrown = escapeOf {
            withContext(Job()) { scanner(SyncProgressPublisher()).dryRunLocked(1L) }
        }

        assertTrue(thrown is CancellationException)
        assertEquals(1, addedActions.size)
        assertNull(survivingAuthorization())
    }

    @Test
    fun `a complete remote root returns the block value and disconnects once`() = runTest {
        stubRootScan()

        val result = scanner(SyncProgressPublisher()).withCompleteRoot(rootScope()) { 7 }

        assertEquals(7, result)
        coVerify(exactly = 1) { client.disconnect() }
    }
}

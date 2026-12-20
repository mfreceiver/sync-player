package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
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
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-001 回收站复活回归（计划 §BUG-001.3 #5/#6）。
 *
 * 端到端因果链：真实 [SyncDeleteExecutor] 执行 DELETE_BOTH → 真实 [SyncRemoteScanner]
 * .dryRunLocked 以「下一次同步」视角复扫同一关系。
 *
 * #5（红测试）依赖**有状态** fake videoRepository：旧 local-first 实现里行真的被删，
 * 下次扫描 local==null → 复活为 DOWNLOAD——静态 stub 无法复现该因果，必须可变。
 *
 * #6（回归锁）远端成功 + 本地删除失败 → 行保留 → 下次镜像 dryRun 推导 DELETE_LOCAL 自愈。
 */
class SyncTrashResurrectionRegressionTest {

    private val videoRepository = mockk<VideoRepository>()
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

    private val deleteExecutor = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository),
        deleteAuthorizations = authorizations,
    )
    private val remoteScanner = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        // A8 接线镜像：与生产 SyncEngine 相同的 store 背景探针（本文件 store 为 mock，
        // 各用例按场景显式 stub probeFinalized，不依赖 relaxed enum 默认值）
        MediaFinalProbe { id, size -> store.probeFinalized(id, size) },
        deleteAuthorizations = authorizations,
    )

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
        username = "u", password = "p"
    )

    /** 有状态 fake：key = relativePath。删除动作真实移除行，下次扫描可见。 */
    private val rows = mutableMapOf<String, VideoItemEntity>()

    private fun seedRow() {
        rows["a.mp4"] = VideoItemEntity(
            id = 7L,
            syncRelationId = 1L,
            relativePath = "a.mp4",
            fileName = "a.mp4",
            fileSize = 1000L,
            remoteModifiedTime = 5000L,
        )
    }

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        coEvery { syncSourceRepository.getByIdWithRevision(10L) } returns (source to "revision")
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        every { storagePaths.toPathUnderBase(any(), any()) } returns "a.mp4"
        // 扫描侧本地映射：直接返回远端相对路径，使 localMap key == 行 key
        every { storagePaths.toLocalRelativePath(any(), any()) } answers { secondArg() }
        // 有状态 fake 接线
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } answers {
            rows[firstArg()]
        }
        coEvery { videoRepository.getById(7L) } answers { rows["a.mp4"] }
        coEvery { videoRepository.deleteMediaRecord(7L) } answers { rows.remove("a.mp4") }
        coEvery { videoRepository.getBySyncRelationId(1L) } answers { rows.values.toList() }
        val trashed = PlaybackRecordEntity(videoItemId = 7L, isTrashed = true)
        coEvery { playbackRepository.getByVideoId(7L) } returns trashed
        coEvery { playbackRepository.getTrashed() } returns listOf(trashed)
        coEvery { client.listFiles(any()) } returns listOf(
            RemoteFile(path = "a.mp4", name = "a.mp4", isDirectory = false, size = 1000L, lastModified = 5000L)
        )
    }

    @Test
    fun `DELETE_BOTH with remote failure is not resurrected by next dryRun`() = runTest {
        stubBasics()
        seedRow()
        // 远端删除失败（网络/权限等）
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } throws SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)

        val actions = remoteScanner.dryRunLocked(1L).toDeleteBoth
        assertEquals(1, actions.size)
        val deleteOk = deleteExecutor.executeDeleteLocked(1L, actions)
        assertFalse(deleteOk)

        // 「下一次同步」视角：远端快照仍含 a.mp4（删除确实没生效）
        coEvery { client.listFiles(any()) } returns listOf(
            RemoteFile(path = "a.mp4", name = "a.mp4", isDirectory = false, size = 1000L, lastModified = 5000L)
        )
        // A8：行在场且元数据相等 → 探测；场景 = 行与 final 均完好在场 → VALID → 仍在回收站内故归 DELETE_BOTH，绝不 DOWNLOAD
        coEvery { store.probeFinalized(7L, 1000L) } returns MediaProbeState.VALID
        val scan = remoteScanner.dryRunLocked(1L)

        // 红线断言：本地行仍在 → 不得推导出 DOWNLOAD 复活
        assertTrue(
            "remote-failed DELETE_BOTH must not resurrect as DOWNLOAD (got ${scan.toDownload.map { it.relativePath }})",
            scan.toDownload.isEmpty()
        )
        assertEquals(listOf("a.mp4"), scan.toDeleteBoth.map { it.relativePath })
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
    }

    @Test
    fun `remote success with local delete failure self-heals as DELETE_LOCAL`() = runTest {
        stubBasics()
        seedRow()
        coEvery { client.quarantineAndDelete(any(), any(), any(), any(), any()) } returns Unit
        // 本地密文删不掉（delete false + checkExistence EXISTS → mediaGone=false）→ 行保留
        coEvery { store.delete(7L) } returns false
        coEvery { store.checkExistence(7L) } returns MediaExistence.EXISTS

        val actions = remoteScanner.dryRunLocked(1L).toDeleteBoth
        assertEquals(1, actions.size)
        val deleteOk = deleteExecutor.executeDeleteLocked(1L, actions)
        assertFalse(deleteOk)

        // 「下一次同步」视角：远端快照已无 a.mp4（ADR-052：远端仍需有其它媒体，空远端会被判为扫描未完成而扣住）
        coEvery { client.listFiles(any()) } returns listOf(
            RemoteFile(path = "other.mp4", name = "other.mp4", isDirectory = false, size = 1000L, lastModified = 5000L)
        )
        val scan = remoteScanner.dryRunLocked(1L)

        val selfHeal = scan.toDelete.singleOrNull { it.relativePath == "a.mp4" }
        assertTrue(
            "kept row must self-heal as DELETE_LOCAL (got ${scan.toDelete.map { it.relativePath }})",
            selfHeal?.type == SyncActionType.DELETE_LOCAL
        )
    }
}

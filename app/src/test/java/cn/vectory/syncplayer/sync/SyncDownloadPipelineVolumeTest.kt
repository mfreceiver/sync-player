package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.TmpProbeState
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外部 SD v2（任务包 B）· 卷路由行为组：
 *  - 快照默认卷只决定新文件落卷；existing 行按自身 volumeId 选目标（切换默认不影响旧文件）。
 *  - 新行占位 PENDING + volumeId/storageFormat 随行落地；CAS 提交携带 expectedOldGeneration。
 *  - 整卷 offline 停派：STORAGE_UNAVAILABLE 不进重试白名单，且同卷后续 action 不再派发。
 *  - CAS 0 行 → 回滚（deleteFinal），绝不复活行。
 */
class SyncDownloadPipelineVolumeTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val storagePaths = mockk<StoragePaths>()
    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>> { every { get() } returns store }
    private val context = mockk<android.content.Context>(relaxed = true)
    private val publisher = SyncProgressPublisher()
    private val deleteExecutor = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, publisher,
        storagePort = LegacySyncStoragePort(storeLazy, videoRepository)
    )
    private val videoMetadataExtractor = mockk<VideoMetadataExtractor>(relaxed = true)
    private val imageMetadataExtractor = mockk<ImageMetadataExtractor>(relaxed = true)
    private val client = mockk<RemoteFileClient>(relaxed = true)
    /** 占位行回滚 CAS 的 DAO 旁路（生产由 SyncEngine 注入同一 VideoItemDao）。 */
    private val videoItemDao = mockk<VideoItemDao>(relaxed = true)

    private val port = FakeSyncStoragePort().apply {
        // P2-18：existing 外部 READY 行沿用其引用与世代。
        refs[42L] = SyncStorageRef(
            id = 42L, volumeId = "external:abc", datasetId = "ds", generation = "gen-7",
            format = SyncStorageFormat.CTR_V2, iv = ByteArray(8), plainSize = 1L,
        )
    }

    private val sut = SyncDownloadPipeline(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
        clientFactory, storagePaths, context, publisher, deleteExecutor,
        storagePort = port,
        videoItemDao = videoItemDao,
    )

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncSourceRepository.getById(10L) } returns SyncSource(
            id = 10L, name = "s", protocol = SyncProtocol.SMB, host = "h", port = 445,
            username = "u", password = "p"
        )
        every { storagePaths.toLocalRelativePath(any(), any()) } answers {
            val base = firstArg<String>()
            val rel = secondArg<String>()
            if (base.isNotEmpty()) "$base/$rel" else rel
        }
        every { clientFactory.create(SyncProtocol.SMB) } returns client
        coEvery { client.downloadTo(any(), any(), any()) } returns true
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns null
    }

    private fun dlAction(name: String = "f.mp4") = SyncAction(SyncActionType.DOWNLOAD, name, 1000L, 0L)

    @Test
    fun `new file targets snapshotted default volume`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"

        assertTrue(sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        assertEquals(listOf("external:abc"), port.newAttemptTargetVolumeIds)
    }

    @Test
    fun `existing row keeps its own volume regardless of default`() = runTest {
        stubBasics()
        port.defaultVolumeId = "internal"
        val existing = VideoItemEntity(
            id = 42L, syncRelationId = 1L, relativePath = "videos/f.mp4", fileName = "f.mp4",
            fileSize = 1L, volumeId = "external:abc", storageFormat = "CTR_V2",
            iv = ByteArray(8), generation = "gen-7",
        )
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns existing
        port.refs[42L] = SyncStorageRef(
            id = 42L, volumeId = "external:abc", datasetId = "ds", generation = "gen-7",
            format = SyncStorageFormat.CTR_V2, iv = ByteArray(8), plainSize = 1L,
        )

        assertTrue(sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        assertEquals(listOf("external:abc"), port.newAttemptTargetVolumeIds)
        // CAS 提交携带 existing 世代（0 行即失败不复活）。
        assertEquals(listOf("gen-7"), port.commitExpectedOldGenerations)
    }

    @Test
    fun `placeholder row is PENDING on target volume with CTR_V2 for external`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        coEvery { videoRepository.upsert(any()) } returns 7L

        assertTrue(sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        val inserted = slot<VideoItemEntity>()
        io.mockk.coVerify { videoRepository.upsert(capture(inserted)) }
        assertEquals("external:abc", inserted.captured.volumeId)
        assertEquals("CTR_V2", inserted.captured.storageFormat)
        assertEquals("PENDING", inserted.captured.storageState)
    }

    @Test
    fun `STORAGE_UNAVAILABLE is not retried and stops dispatching remaining actions on that volume`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        port.sinkErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE

        val result = sut.executeSyncLocked(
            1L, listOf(dlAction("a.mp4"), dlAction("b.mp4"), dlAction("c.mp4")), emptyList()
        )

        // 第一个 action 失败后整卷停派：后续同卷 action 不再 openWriteSink（也不进 3 次重试）。
        assertEquals(1, port.openSinkCount)
        assertEquals(0, port.commitCount)
        assertTrue(!result)
    }

    @Test
    fun `CAS zero rows on external volume keeps winner row and only reclaims own attempt file`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        coEvery { videoRepository.upsert(any()) } returns 7L
        port.commitRows = 0

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue(!result)
        // P0-4：CAS=0 可能是并发赢家已推进 generation——绝不 deleteById（保赢家行/旧 READY 引用）。
        io.mockk.coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        // 外部卷世代隔离路径：只回收本失败 attempt 的文件。
        assertTrue(port.deleteFinalCount >= 1)
    }

    @Test
    fun `CAS zero rows on internal volume keeps row and never deletes shared final path`() = runTest {
        stubBasics()
        port.defaultVolumeId = "internal"
        coEvery { videoRepository.upsert(any()) } returns 7L
        port.commitRows = 0

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue(!result)
        // P0-4：内部卷 final 同路径可能已被并发赢家重写——不删 final、不删行。
        io.mockk.coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        assertEquals(0, port.deleteFinalCount)
    }

    /**
     * P2-18（sol）：外部 rename 替换（existing 外部 READY 行）在 finalize 后、
     * CAS DB 提交前崩溃（verifyReadable 抛 STORAGE_UNAVAILABLE——卷被拔走）：
     * 重启后旧 READY 行与引用必须保留——只回收新 attempt 的世代文件，绝不 deleteById。
     */
    @Test
    fun `crash after finalize on external rename keeps existing READY row`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        val existing = VideoItemEntity(
            id = 42L, syncRelationId = 1L, relativePath = "videos/f.mp4", fileName = "f.mp4",
            fileSize = 1L, volumeId = "external:abc", storageFormat = "CTR_V2",
            iv = ByteArray(8), generation = "gen-7",
        )
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns existing
        port.verifyErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE

        val result = sut.executeSyncLocked(1L, listOf(dlAction()), emptyList())

        assertTrue(!result)
        // 旧 READY 行保留（重启后 probe 修复路径接管）；绝不因缺卡删行/删旧世代 final。
        io.mockk.coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        // 只回收本次失败 attempt 的 final（新世代，路径隔离）。
        assertTrue(port.deleteFinalCount >= 1)
    }
    @Test
    fun `cancellation from CAS conflict cleanup propagates without cleaning twice`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        port.commitRows = 0
        port.deleteFinalCancellation = CancellationException()
        val thrown = runCatching { sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()) }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, port.deleteFinalCount)
        io.mockk.coVerify(exactly = 0) { videoRepository.deleteById(any()) }
    }

    @Test
    fun `uncertain external finalize preserves previous READY generation`() = runTest {
        for (probe in listOf(TmpProbeState.UNKNOWN, TmpProbeState.ABSENT)) {
            stubBasics()
            val existing = VideoItemEntity(
                id = 42L, syncRelationId = 1L, relativePath = "videos/f.mp4", fileName = "f.mp4",
                fileSize = 1L, volumeId = "external:abc", storageFormat = "CTR_V2",
                iv = ByteArray(8), generation = "gen-7",
            )
            coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns existing
            port.finalizeErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE
            port.tmpProbe = probe
            port.deleteFinalCount = 0

            assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

            io.mockk.coVerify(exactly = 0) { videoRepository.deleteById(42L) }
            io.mockk.coVerify(exactly = 0) { videoRepository.deleteMediaRecord(42L) }
            assertEquals(if (probe == TmpProbeState.ABSENT) 1 else 0, port.deleteFinalCount)
            assertEquals("gen-7", port.resolveRef(42L)?.generation)
        }
    }

    // ------------------------------------------------------------------
    // 占位行回滚 CAS + 异卷世代隔离
    //  - existing == null 且 finalize 不确定：占位行只经 CAS 回滚（主键 + 占位快照 dateSynced）。
    //  - existing != null（外部 READY 行）：任何阶段失败/取消都不删旧行、不删旧世代文件。
    // ------------------------------------------------------------------

    /** 外部卷已有 READY 行：引用 gen-7（见 [port.refs]）。 */
    private fun externalReadyRow() = VideoItemEntity(
        id = 42L, syncRelationId = 1L, relativePath = "videos/f.mp4", fileName = "f.mp4",
        fileSize = 1L, volumeId = "external:abc", storageFormat = "CTR_V2",
        iv = ByteArray(8), generation = "gen-7", storageState = "READY",
    )

    /** 本次执行 upsert 过的占位行快照（按调用顺序）。 */
    private val upsertedPlaceholders = mutableListOf<VideoItemEntity>()

    /** 新行占位：upsert 记录快照并分配主键 7L。 */
    private fun stubPlaceholderUpsert() {
        coEvery { videoRepository.upsert(any()) } coAnswers {
            upsertedPlaceholders.add(firstArg())
            7L
        }
    }

    /** 失败终态：结构化 outcome + 进度计数都保留「1 个失败、0 个完成」。 */
    private suspend fun verifyFailedOutcomeCountedOnce() {
        val outcome = slot<SyncOutcome>()
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, capture(outcome)) }
        assertEquals(SyncOutcome.Status.PARTIAL_FAILED, outcome.captured.status)
        assertEquals(1, outcome.captured.failedCount)
        assertEquals(SyncPhase.PARTIAL_FAILED, publisher.value.phase)
        assertEquals(1, publisher.value.failedFiles)
        assertEquals(0, publisher.value.completedFiles)
    }

    private suspend fun TestScope.checkNewFilePlaceholderRollback(probe: TmpProbeState) {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        stubPlaceholderUpsert()
        // 终态码不入重试白名单 ⇒ 恰一次 attempt，调用次数可精确断言。
        port.finalizeErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE
        port.tmpProbe = probe

        assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        val placeholder = upsertedPlaceholders.single()
        // 新行：插入时 id 为 0，主键 7L 由 upsert 分配。
        assertEquals(0L, placeholder.id)
        assertEquals("PENDING", placeholder.storageState)
        assertEquals("external:abc", placeholder.volumeId)
        // 占位行只经 CAS 回滚：主键 + 占位快照的 dateSynced。行若已被并发写入推进
        // （dateSynced 变化 / 升级为 READY），DAO 返回 0 行——绝不退回无条件删行。
        coVerify(exactly = 1) { videoItemDao.deletePendingSyncPlaceholder(7L, placeholder.dateSynced) }
        coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        // 世代隔离：只按 tmp 探测结果处理本 attempt 的文件，别的一律不动。
        val ownGeneration = port.createdGenerations.single()
        val expectedDeletes = if (probe == TmpProbeState.ABSENT) listOf(ownGeneration) else emptyList()
        assertEquals(expectedDeletes, port.deletedFinalGenerations)
        val expectedCancels = if (probe == TmpProbeState.PRESENT) listOf(ownGeneration) else emptyList()
        assertEquals(expectedCancels, port.cancelledGenerations)
        verifyFailedOutcomeCountedOnce()
    }

    @Test
    fun `new external file with uncertain finalize rolls back its own placeholder by CAS`() = runTest {
        checkNewFilePlaceholderRollback(TmpProbeState.ABSENT)
    }

    @Test
    fun `new external file with tmp still present rolls back placeholder and cancels only that tmp`() = runTest {
        checkNewFilePlaceholderRollback(TmpProbeState.PRESENT)
    }

    @Test
    fun `new external file with unknown tmp probe rolls back placeholder and touches no file`() = runTest {
        checkNewFilePlaceholderRollback(TmpProbeState.UNKNOWN)
    }

    @Test
    fun `retried uncertain finalize rolls back each attempt placeholder with its own CAS snapshot`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        stubPlaceholderUpsert()
        // 瞬态码在白名单内：3 次 attempt 各自 upsert 新占位、各自回滚。
        port.finalizeErrorCode = SyncErrorCode.STORAGE_IO_TRANSIENT
        port.tmpProbe = TmpProbeState.ABSENT

        assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        val placeholders = upsertedPlaceholders
        assertEquals(3, placeholders.size)
        coVerify(exactly = 3) { videoItemDao.deletePendingSyncPlaceholder(7L, any()) }
        placeholders.groupingBy { it.dateSynced }.eachCount().forEach { (dateSynced, count) ->
            coVerify(exactly = count) { videoItemDao.deletePendingSyncPlaceholder(7L, dateSynced) }
        }
        coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        // 每次只回收当次 attempt 的世代文件，三次互不相同。
        assertEquals(3, port.createdGenerations.toSet().size)
        assertEquals(port.createdGenerations, port.deletedFinalGenerations)
    }

    @Test
    fun `placeholder CAS returning zero rows never falls back to an unconditional delete`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        stubPlaceholderUpsert()
        // 占位行已被并发写入推进（dateSynced/状态不再匹配快照）⇒ CAS 0 行。
        coEvery { videoItemDao.deletePendingSyncPlaceholder(any(), any()) } returns 0
        port.finalizeErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE
        port.tmpProbe = TmpProbeState.ABSENT

        assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        val placeholderSync = upsertedPlaceholders.single().dateSynced
        coVerify(exactly = 1) { videoItemDao.deletePendingSyncPlaceholder(7L, placeholderSync) }
        // CAS 0 行后行已不属于本次 attempt：绝不退回 deleteById。
        coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        assertEquals(listOf(port.createdGenerations.single()), port.deletedFinalGenerations)
    }

    /**
     * 旧行未删（任何删行入口都未触发）+ 旧世代引用与旧世代文件完好。
     * fake 的提交会推进 `refs`：回滚后引用仍是 gen-7，才证明没有任何路径改写过引用。
     */
    private suspend fun verifyReadyRowAndOldGenerationKept() {
        coVerify(exactly = 0) { videoRepository.deleteById(any()) }
        coVerify(exactly = 0) { videoRepository.deleteMediaRecord(any()) }
        coVerify(exactly = 0) { videoItemDao.deletePendingSyncPlaceholder(any(), any()) }
        // 已有行复用主键：不得再 upsert 占位行。
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
        assertEquals("gen-7", port.resolveRef(42L)?.generation)
        assertTrue("gen-7" !in port.deletedFinalGenerations)
    }

    private suspend fun TestScope.checkReadyRowKept(probe: TmpProbeState, expectedDeletes: Int, expectedCancels: Int) {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns externalReadyRow()
        port.finalizeErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE
        port.tmpProbe = probe

        assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        verifyReadyRowAndOldGenerationKept()
        // PRESENT ⇒ tmp 仍在，只取消本 attempt 的 tmp；ABSENT ⇒ rename 已完成，只回收本 attempt
        // 的新世代 final；UNKNOWN ⇒ 不确定，文件一律不动。
        assertEquals(List(expectedDeletes) { port.createdGenerations.single() }, port.deletedFinalGenerations)
        assertEquals(List(expectedCancels) { port.createdGenerations.single() }, port.cancelledGenerations)
        verifyFailedOutcomeCountedOnce()
    }

    @Test
    fun `existing external READY row survives uncertain finalize with tmp present`() = runTest {
        checkReadyRowKept(TmpProbeState.PRESENT, expectedDeletes = 0, expectedCancels = 1)
    }

    @Test
    fun `existing external READY row survives uncertain finalize with tmp absent`() = runTest {
        checkReadyRowKept(TmpProbeState.ABSENT, expectedDeletes = 1, expectedCancels = 0)
    }

    @Test
    fun `existing external READY row survives uncertain finalize with unknown tmp probe`() = runTest {
        checkReadyRowKept(TmpProbeState.UNKNOWN, expectedDeletes = 0, expectedCancels = 0)
    }

    @Test
    fun `existing external READY row survives download failure before finalize`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns externalReadyRow()
        // tmp 尚未创建即失败（NOT_FINALIZED）：只取消本 attempt。
        port.sinkErrorCode = SyncErrorCode.STORAGE_UNAVAILABLE

        assertTrue(!sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()))

        verifyReadyRowAndOldGenerationKept()
        assertEquals(1, port.cancelCount)
        // 取消的只能是本次 attempt 的世代，旧世代 gen-7 从未被 cancel 触达。
        assertEquals(port.createdGenerations, port.cancelledGenerations)
        assertEquals(emptyList<String>(), port.deletedFinalGenerations)
        verifyFailedOutcomeCountedOnce()
    }

    @Test
    fun `cancellation while downloading over an external READY row keeps row and old generation`() = runTest {
        stubBasics()
        port.defaultVolumeId = "external:abc"
        coEvery { videoRepository.getByRelativePathAndRelationId(any(), 1L) } returns externalReadyRow()
        coEvery { client.downloadTo(any(), any(), any()) } throws CancellationException("cancelled")

        val thrown = runCatching { sut.executeSyncLocked(1L, listOf(dlAction()), emptyList()) }.exceptionOrNull()

        // CancellationException 先传播，清理只取消本 attempt 的 tmp。
        assertTrue(thrown is CancellationException)
        verifyReadyRowAndOldGenerationKept()
        assertEquals(1, port.cancelCount)
        // 取消的只能是本次 attempt 的世代，旧世代 gen-7 从未被 cancel 触达。
        assertEquals(port.createdGenerations, port.cancelledGenerations)
        assertEquals(emptyList<String>(), port.deletedFinalGenerations)
        assertEquals(SyncPhase.CANCELLED, publisher.value.phase)
    }

}

/** 端口 fake：记录调用面，行为可注入（sink 失败码 / 提交行数 / 卷可用性）。 */
private class FakeSyncStoragePort(
    var defaultVolumeId: String = VOLUME_ID_INTERNAL,
    var sinkErrorCode: SyncErrorCode? = null,
    var verifyErrorCode: SyncErrorCode? = null,
    var commitRows: Int = 1,
) : SyncStoragePort {

    val refs = mutableMapOf<Long, SyncStorageRef>()
    val newAttemptTargetVolumeIds = mutableListOf<String>()
    val commitExpectedOldGenerations = mutableListOf<String?>()
    var openSinkCount = 0
    var commitCount = 0
    var deleteFinalCount = 0
    var cancelCount = 0
    /** cancel 实际触达的世代（按调用顺序）——只允许取消本 attempt 的 tmp，绝不触碰旧世代。 */
    val cancelledGenerations = mutableListOf<String>()
    var deleteFinalCancellation: CancellationException? = null
    var finalizeErrorCode: SyncErrorCode? = null
    var tmpProbe = TmpProbeState.ABSENT
    /** 每次 newAttempt 分配的独立世代号（按调用顺序）。 */
    val createdGenerations = mutableListOf<String>()
    /** deleteFinal 实际触碰到的世代（按调用顺序）——用于断言旧世代 gen-7 从不被回收。 */
    val deletedFinalGenerations = mutableListOf<String>()

    private var attemptCounter = 0

    override suspend fun snapshotDefaultVolume(): SyncVolumeTarget = SyncVolumeTarget(defaultVolumeId)

    override suspend fun resolveRef(id: Long): SyncStorageRef? = refs[id]

    override suspend fun defaultWriteVolumeId(): String = defaultVolumeId

    override suspend fun setDefaultWriteVolume(volumeId: String): Boolean = true

    override fun isExternalVolume(volumeId: String): Boolean = volumeId != VOLUME_ID_INTERNAL

    override fun isVolumeAvailable(volumeId: String): Boolean = true

    override suspend fun listVolumes(): List<SyncVolumeInfo> =
        listOf(
            SyncVolumeInfo(VOLUME_ID_INTERNAL, false, true, Long.MAX_VALUE),
            SyncVolumeInfo(defaultVolumeId, isExternalVolume(defaultVolumeId), true, Long.MAX_VALUE),
        )

    override suspend fun registerExternalVolume(): String? = null

    override suspend fun unregisterExternalVolume(volumeId: String): Boolean = false

    override suspend fun newAttempt(id: Long, target: SyncVolumeTarget, expectedLength: Long): SyncWriteAttempt {
        newAttemptTargetVolumeIds.add(target.volumeId)
        // 世代隔离：每次 attempt 独立世代号，deleteFinal/cancel 只会经传入的 attempt 触达自己的世代。
        val generation = "gen-attempt-${attemptCounter++}"
        createdGenerations.add(generation)
        return SyncWriteAttempt(
            SyncStorageRef(
                id = id, volumeId = target.volumeId, generation = generation, plainSize = expectedLength,
            ),
            attemptId = "a$attemptCounter",
        )
    }

    override suspend fun openWriteSink(attempt: SyncWriteAttempt): OutputStream {
        openSinkCount++
        sinkErrorCode?.let { throw SyncException(it, SyncOperation.DOWNLOAD) }
        return mockk(relaxed = true)
    }

    override suspend fun finalize(attempt: SyncWriteAttempt): Boolean {
        finalizeErrorCode?.let { throw SyncException(it, SyncOperation.DOWNLOAD) }
        return true
    }

    override suspend fun verifyReadable(attempt: SyncWriteAttempt) {
        verifyErrorCode?.let { throw SyncException(it, SyncOperation.DOWNLOAD) }
    }

    override suspend fun cancel(attempt: SyncWriteAttempt) {
        cancelCount++
        cancelledGenerations.add(checkNotNull(attempt.ref.generation) { "attempt must carry a generation" })
    }

    override suspend fun probePendingTmp(attempt: SyncWriteAttempt): TmpProbeState = tmpProbe

    override suspend fun deleteFinal(attempt: SyncWriteAttempt): Boolean {
        deleteFinalCount++
        deletedFinalGenerations.add(checkNotNull(attempt.ref.generation) { "attempt must carry a generation" })
        deleteFinalCancellation?.let { throw it }
        return true
    }

    override suspend fun probeFinalized(id: Long, expectedSize: Long): MediaProbeState =
        MediaProbeState.VALID

    override suspend fun probeFinalized(ref: StorageRef, expectedSize: Long): MediaProbeState =
        MediaProbeState.VALID

    override suspend fun usableSpace(target: SyncVolumeTarget): SyncSpaceOutcome =
        SyncSpaceOutcome.Available(Long.MAX_VALUE)

    override suspend fun checkMediaExistence(id: Long): MediaExistence = MediaExistence.NOT_FOUND

    override suspend fun checkThumbExistence(id: Long): MediaExistence = MediaExistence.NOT_FOUND

    override suspend fun deleteMedia(id: Long): Boolean = true

    override suspend fun deleteThumb(id: Long): Boolean = true

    override suspend fun writeThumb(id: Long, bytes: ByteArray): Unit =
        error("writeThumb is not expected in this test")

    override suspend fun writeThumb(ref: StorageRef, bytes: ByteArray): Unit =
        error("writeThumb is not expected in this test")

    override suspend fun ownedVolumeIds(): Set<String> = setOf(defaultVolumeId)

    override suspend fun deleteAllOwned(volumeId: String, datasetId: String?): Pair<Int, Int> = 0 to 0

    override suspend fun updateSyncStorageMetadata(
        attempt: SyncWriteAttempt,
        expectedOldGeneration: String?,
        fileSize: Long,
        remoteModifiedTime: Long?,
        dateSynced: Long,
    ): Int {
        commitCount++
        commitExpectedOldGenerations.add(expectedOldGeneration)
        // 有状态提交：CAS 命中即把引用推进到本次 attempt 的世代——失败/回滚后仍是旧世代才说明引用未被改写。
        if (commitRows > 0) refs[attempt.ref.id] = attempt.ref
        return commitRows
    }
}

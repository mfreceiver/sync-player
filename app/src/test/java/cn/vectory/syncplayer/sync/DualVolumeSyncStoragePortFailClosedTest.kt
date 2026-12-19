package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.entity.StorageDatasetEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.volume.FileStat
import cn.vectory.syncplayer.storage.volume.MediaVolume
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * M8 · 删除 fail-closed（AGENTS.md 安全红线 6）在双卷端口上的契约：
 *  - 存在性探测「不确定」（strictStat → IoError / 抛异常 / 取消）一律返回失败，
 *    绝不按「猜测不存在」删除文件或向上报 AlreadyMissing（那会让上层删行）；
 *  - 只有明确的 NOT_FOUND 才视为缺失；
 *  - 入口：removeLocalFiles / removeConfirmedFiles / checkMediaExistence / checkThumbExistence /
 *    deleteMedia / deleteThumb。
 *
 * 与 [DualVolumeSyncStoragePortTest]（卷登记 / 缺卡恢复）分开：这里全部用严格 mock，
 * 任何未声明的存储调用都会直接抛错，而不是被宽松假对象吞掉。
 * 断言只看枚举 / 调用次数 / 路径，不看用户文案。
 */
class DualVolumeSyncStoragePortFailClosedTest {

    private val store = mockk<MediaFileStore>()
    private val storeLazy = mockk<Lazy<MediaFileStore>>()
    private val registry = mockk<MediaVolumeRegistry>()
    private val videoRepository = mockk<VideoRepository>()
    private val datasetDao = mockk<StorageDatasetDao>()
    private val prefs = mockk<UserPreferencesRepository>()
    private val context = mockk<Context>()
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val volume = mockk<MediaVolume>()

    /** 行 42：外部卷上 READY 的 CTR_V2 引用（拥有真实字节）。 */
    private val row = VideoItemEntity(
        id = 42, relativePath = "f.mp4", fileName = "f.mp4", fileSize = 10,
        volumeId = "external:u1", storageFormat = "CTR_V2", generation = "gen", iv = ByteArray(8)
    )
    private val mediaPath = MediaPaths.externalMediaRelPath("ds", row.id, "gen")
    private val thumbPath = MediaPaths.externalThumbRelPath("ds", row.id, "gen")

    private lateinit var sut: DualVolumeSyncStoragePort

    /** 非 null 时 strictStat 直接抛出（模拟 provider 异常 / 取消）。 */
    private var statFailure: Throwable? = null

    @Before
    fun setUp() {
        every { storeLazy.get() } returns store
        coEvery { datasetDao.get() } returns StorageDatasetEntity(datasetId = "ds")
        every { registry.resolve(row.volumeId) } returns volume
        every { registry.isAvailable(row.volumeId) } returns true
        coEvery { videoRepository.getById(row.id) } returns row
        sut = DualVolumeSyncStoragePort(
            storeLazy, registry, videoRepository, datasetDao, prefs, dispatcher, VolumeReadiness(), context,
        ) { 0L }
    }

    /** 每次按路径应答 strictStat；脚本按调用顺序弹出，只剩最后一个时重复它。 */
    private fun statScript(media: List<FileStat>, thumb: List<FileStat> = listOf(FileStat.Missing)) {
        val mediaScript = ArrayDeque(media)
        val thumbScript = ArrayDeque(thumb)
        every { volume.strictStat(any()) } answers {
            statFailure?.let { failure -> throw failure }
            val script = if (firstArg<String>() == mediaPath) mediaScript else thumbScript
            if (script.size > 1) script.removeFirst() else script.first()
        }
    }

    private fun verifyNothingDeleted() {
        coVerify(exactly = 0) { store.deleteRef(any()) }
        coVerify(exactly = 0) { store.deleteThumb(any<StorageRef>()) }
        coVerify(exactly = 0) { store.delete(any()) }
        verify(exactly = 0) { volume.delete(any()) }
    }

    /** 只接受 [SyncException]；取消与其他异常原样上抛，测试直接失败。 */
    private suspend fun expectSyncException(block: suspend () -> Unit): SyncException {
        try {
            block()
        } catch (e: SyncException) {
            return e
        }
        throw AssertionError("expected SyncException")
    }

    /** 返回 block 抛出的异常（未抛出返回 null），供调用方断言异常类型。 */
    private suspend fun captureThrown(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: Exception) {
        e
    }

    // ---- 正向路径：证明探测确实经过 strictStat，fail-closed 断言不是空转 ----

    @Test
    fun `explicit NOT_FOUND is the only probe result treated as missing`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.Missing))

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.AlreadyMissing, outcome)
        // media + thumb 各探测一次；缺失即无需删除。
        verify(exactly = 1) { volume.strictStat(mediaPath) }
        verify(exactly = 1) { volume.strictStat(thumbPath) }
        verifyNothingDeleted()
    }

    @Test
    fun `existing media and thumb are deleted only after both probes report EXISTS`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.Exists(10)), thumb = listOf(FileStat.Exists(1)))
        coEvery { store.deleteRef(any()) } returns true
        coEvery { store.deleteThumb(any<StorageRef>()) } returns true

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.Removed, outcome)
        verify(exactly = 1) { volume.strictStat(mediaPath) }
        verify(exactly = 1) { volume.strictStat(thumbPath) }
        coVerify(exactly = 1) { store.deleteRef(any()) }
        coVerify(exactly = 1) { store.deleteThumb(any<StorageRef>()) }
    }

    // ---- media 探测 IO_ERROR：返回失败，零删除 ----

    @Test
    fun `media probe IO_ERROR fails local removal without deleting anything`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.IoError("EIO")))

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), outcome)
        // 只有 media 的一次 stat：缩略图探测与删除都不发生。
        verify(exactly = 1) { volume.strictStat(any()) }
        verifyNothingDeleted()
    }

    @Test
    fun `media probe IO_ERROR fails confirmed removal without deleting anything`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.IoError("EACCES")))
        val snapshot = (sut.resolveRemovalRef(row.id) as RefResolution.Ready).snapshot

        val outcome = sut.removeConfirmedFiles(snapshot)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), outcome)
        verify(exactly = 1) { volume.strictStat(any()) }
        verifyNothingDeleted()
    }

    @Test
    fun `media probe IO_ERROR fails both-ends removal without deleting anything`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.IoError("EIO")))

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.BothEnds)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), outcome)
        verifyNothingDeleted()
    }

    // ---- 缩略图探测 IO_ERROR：THUMBNAIL_ERROR，缩略图绝不删除 ----

    @Test
    fun `thumb probe IO_ERROR after media removal fails with THUMBNAIL_ERROR and keeps the thumb`() =
        runTest(dispatcher) {
            statScript(media = listOf(FileStat.Exists(10)), thumb = listOf(FileStat.IoError("EIO")))
            coEvery { store.deleteRef(any()) } returns true

            val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

            assertEquals(DeleteOutcome.Failed(SyncErrorCode.THUMBNAIL_ERROR), outcome)
            coVerify(exactly = 1) { store.deleteRef(any()) }
            coVerify(exactly = 0) { store.deleteThumb(any<StorageRef>()) }
        }

    @Test
    fun `thumb probe IO_ERROR on already missing media never reports AlreadyMissing`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.Missing), thumb = listOf(FileStat.IoError("EIO")))

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        // 若把 IO_ERROR 当 NOT_FOUND 会返回 AlreadyMissing ⇒ 上层删行；必须失败以保留行。
        assertEquals(DeleteOutcome.Failed(SyncErrorCode.THUMBNAIL_ERROR), outcome)
        verifyNothingDeleted()
    }

    // ---- 探测抛异常 / 取消 ----

    @Test
    fun `probe throwing an unexpected exception maps to STORAGE_IO_TRANSIENT and deletes nothing`() =
        runTest(dispatcher) {
            statFailure = IllegalStateException("provider exploded /secret/path")
            statScript(media = listOf(FileStat.Exists(10)))

            val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_IO_TRANSIENT), outcome)
            verifyNothingDeleted()
        }

    @Test
    fun `probe throwing StorageAccessFailure maps its reason and deletes nothing`() = runTest(dispatcher) {
        statFailure = StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)
        statScript(media = listOf(FileStat.Exists(10)))

        val unavailable = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        statFailure = StorageAccessFailure(StorageAccessFailure.Reason.KEY_UNAVAILABLE)
        val keyLost = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_UNAVAILABLE), unavailable)
        assertEquals(DeleteOutcome.Failed(SyncErrorCode.KEY_UNAVAILABLE), keyLost)
        verifyNothingDeleted()
    }

    @Test
    fun `cancellation during the probe propagates and deletes nothing`() = runTest(dispatcher) {
        statFailure = CancellationException("cancelled")
        statScript(media = listOf(FileStat.Exists(10)))

        // 红线 2：取消必须原样传播（不是 Failed，也不是 NOT_FOUND），且不能触发任何删除。
        assertTrue(captureThrown { sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy) } is CancellationException)
        verifyNothingDeleted()
    }

    // ---- 删除失败后的复查：IO_ERROR 不是「已经不存在」 ----

    @Test
    fun `failed delete whose recheck reports IO_ERROR is a failure not an already-missing file`() =
        runTest(dispatcher) {
            statScript(
                media = listOf(FileStat.Exists(10), FileStat.IoError("EIO")),
                thumb = listOf(FileStat.Exists(1)),
            )
            coEvery { store.deleteRef(any()) } returns false

            val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), outcome)
            coVerify(exactly = 1) { store.deleteRef(any()) }
            coVerify(exactly = 0) { store.deleteThumb(any<StorageRef>()) }
            verify(exactly = 2) { volume.strictStat(mediaPath) }
            verify(exactly = 0) { volume.strictStat(thumbPath) }
        }

    @Test
    fun `failed thumb delete whose recheck reports IO_ERROR is a failure`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.Exists(10)), thumb = listOf(FileStat.Exists(1), FileStat.IoError("EIO")))
        coEvery { store.deleteRef(any()) } returns true
        coEvery { store.deleteThumb(any<StorageRef>()) } returns false

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.THUMBNAIL_ERROR), outcome)
        coVerify(exactly = 1) { store.deleteThumb(any<StorageRef>()) }
        verify(exactly = 2) { volume.strictStat(thumbPath) }
    }

    // ---- 卷不可用 / 占位行 / 引用不可解析：同样零删除 ----

    @Test
    fun `missing card fails with STORAGE_UNAVAILABLE before any probe or delete`() = runTest(dispatcher) {
        every { registry.resolve(row.volumeId) } returns null

        val outcome = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_UNAVAILABLE), outcome)
        verify(exactly = 0) { volume.strictStat(any()) }
        verifyNothingDeleted()
    }

    @Test
    fun `pending placeholder row without bytes fails closed and orphan cleanup only reports Changed`() =
        runTest(dispatcher) {
            val expected = (sut.resolveRemovalRef(row.id) as RefResolution.Ready).snapshot
            // 合法占位行：PENDING 且不带 iv/generation（尚不拥有任何字节）。
            coEvery { videoRepository.getById(row.id) } returns
                row.copy(storageState = "PENDING", iv = null, generation = null)

            val local = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)
            val orphan = sut.removeLocalFiles(row.id, RemovalIntent.Orphan(expected))

            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), local)
            assertEquals(DeleteOutcome.Changed, orphan)
            verify(exactly = 0) { volume.strictStat(any()) }
            verifyNothingDeleted()
        }

    @Test
    fun `malformed pending row carrying a generation is invalid and fails closed for every intent`() =
        runTest(dispatcher) {
            val expected = (sut.resolveRemovalRef(row.id) as RefResolution.Ready).snapshot
            // 非法布局：PENDING 却带 iv/generation —— 可能以另一格式持有真实文件，
            // 绝不按"猜测不存在"处理。
            coEvery { videoRepository.getById(row.id) } returns row.copy(storageState = "PENDING")

            val local = sut.removeLocalFiles(row.id, RemovalIntent.LocalCopy)
            val orphan = sut.removeLocalFiles(row.id, RemovalIntent.Orphan(expected))
            val bothEnds = sut.removeLocalFiles(row.id, RemovalIntent.BothEnds)

            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), local)
            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), orphan)
            assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), bothEnds)
            verify(exactly = 0) { volume.strictStat(any()) }
            verifyNothingDeleted()
        }

    @Test
    fun `delete by id without a resolvable READY reference returns false and touches no file`() =
        runTest(dispatcher) {
            coEvery { videoRepository.getById(row.id) } returns null

            val mediaDeleted = sut.deleteMedia(row.id)
            val thumbDeleted = sut.deleteThumb(row.id)

            assertFalse(mediaDeleted)
            assertFalse(thumbDeleted)
            assertEquals(MediaExistence.IO_ERROR("reference"), sut.checkMediaExistence(row.id))
            assertEquals(MediaExistence.IO_ERROR("reference"), sut.checkThumbExistence(row.id))
            verify(exactly = 0) { volume.strictStat(any()) }
            verifyNothingDeleted()
        }

    // ---- 存在性探测入口：不确定就报 IO_ERROR，绝不报 NOT_FOUND ----

    @Test
    fun `existence probes surface IO_ERROR instead of NOT_FOUND when stat is uncertain`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.IoError("EIO")), thumb = listOf(FileStat.IoError("EIO")))

        assertTrue(sut.checkMediaExistence(row.id) is MediaExistence.IO_ERROR)
        assertTrue(sut.checkThumbExistence(row.id) is MediaExistence.IO_ERROR)
        verify(exactly = 1) { volume.strictStat(mediaPath) }
        verify(exactly = 1) { volume.strictStat(thumbPath) }
        verifyNothingDeleted()
    }

    @Test
    fun `existence probes throw a structured SyncException when stat throws and never claim NOT_FOUND`() =
        runTest(dispatcher) {
            statFailure = IllegalStateException("provider exploded /secret/path")
            statScript(media = listOf(FileStat.Exists(10)))

            val transient = expectSyncException { sut.checkMediaExistence(row.id) }

            statFailure = StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)
            val unavailable = expectSyncException { sut.checkThumbExistence(row.id) }

            // checkMediaExistence / checkThumbExistence 不吞异常：不确定 = 结构化异常上抛，
            // 绝不返回 NOT_FOUND（调用方按 SyncException.fail-closed）。
            assertEquals(SyncErrorCode.STORAGE_IO_TRANSIENT, transient.code)
            assertEquals(SyncOperation.DELETE, transient.operation)
            assertEquals(SyncErrorCode.STORAGE_UNAVAILABLE, unavailable.code)
            verifyNothingDeleted()
        }

    @Test
    fun `existence probes distinguish EXISTS NOT_FOUND and IO_ERROR per path`() = runTest(dispatcher) {
        statScript(media = listOf(FileStat.Exists(10)), thumb = listOf(FileStat.Missing))

        assertEquals(MediaExistence.EXISTS, sut.checkMediaExistence(row.id))
        assertEquals(MediaExistence.NOT_FOUND, sut.checkThumbExistence(row.id))
        verifyNothingDeleted()
    }
}

package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Stage 7c：缩略图写入经 [SyncStoragePort]——生产实现只做纯委托：
 * 恰一次转给 [MediaFileStore.writeThumb]（参数同一实例），store 抛什么就原样抛什么
 * （不翻译、不吞、不重试；[CancellationException] 照常传播）。大小上限与 tmp→rename
 * 两阶段写仍留在 store（[MediaFileStoreRefTest] 覆盖），端口不复制、不弱化。
 */
class DualVolumeSyncStoragePortThumbWriteTest {

    private val store = mockk<MediaFileStore>()
    private val storeLazy = mockk<Lazy<MediaFileStore>>()
    private val registry = mockk<MediaVolumeRegistry>(relaxed = true)
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val datasetDao = mockk<StorageDatasetDao>()
    private val prefs = mockk<UserPreferencesRepository>(relaxed = true)
    private val context = mockk<Context>()
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val readiness = VolumeReadiness()

    private lateinit var sut: DualVolumeSyncStoragePort

    private val ref = StorageRef(
        id = 42L,
        volumeId = "external:u1",
        datasetId = "ds",
        generation = "g7",
        format = StorageFormat.CTR_V2,
        iv = ByteArray(8),
        plainSize = 10L,
    )

    @Before
    fun setUp() {
        every { storeLazy.get() } returns store
        sut = DualVolumeSyncStoragePort(
            storeLazy, registry, videoRepository, datasetDao, prefs, dispatcher, readiness, context,
        )
    }

    @Test
    fun `by-id thumbnail write delegates to the store exactly once with the same arguments`() = runTest(dispatcher) {
        val bytes = byteArrayOf(1, 2, 3)
        val idSlot = slot<Long>()
        val bytesSlot = slot<ByteArray>()
        coEvery { store.writeThumb(capture(idSlot), capture(bytesSlot)) } just runs

        sut.writeThumb(42L, bytes)

        coVerify(exactly = 1) { store.writeThumb(any<Long>(), any()) }
        coVerify(exactly = 0) { store.writeThumb(any<StorageRef>(), any()) }
        assertEquals(42L, idSlot.captured)
        assertSame(bytes, bytesSlot.captured)
    }

    @Test
    fun `committed-ref thumbnail write delegates to the store exactly once with the same arguments`() =
        runTest(dispatcher) {
            val bytes = byteArrayOf(4, 5)
            val refSlot = slot<StorageRef>()
            val bytesSlot = slot<ByteArray>()
            coEvery { store.writeThumb(capture(refSlot), capture(bytesSlot)) } just runs

            sut.writeThumb(ref, bytes)

            coVerify(exactly = 1) { store.writeThumb(any<StorageRef>(), any()) }
            coVerify(exactly = 0) { store.writeThumb(any<Long>(), any()) }
            assertSame(ref, refSlot.captured)
            assertSame(bytes, bytesSlot.captured)
        }

    @Test
    fun `by-id thumbnail write rethrows the store failure unchanged`() = runTest(dispatcher) {
        val failure = IOException("thumb io")
        coEvery { store.writeThumb(any<Long>(), any()) } throws failure

        val thrown = try {
            sut.writeThumb(42L, byteArrayOf(1))
            null
        } catch (e: Throwable) {
            e
        }

        assertSame(failure, thrown)
    }

    @Test
    fun `committed-ref thumbnail write rethrows the store failure unchanged`() = runTest(dispatcher) {
        val failure = StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)
        coEvery { store.writeThumb(any<StorageRef>(), any()) } throws failure

        val thrown = try {
            sut.writeThumb(ref, byteArrayOf(1))
            null
        } catch (e: Throwable) {
            e
        }

        // 不翻译成 SyncException：缩略图失败由调用方按非致命 miss 处理。
        assertSame(failure, thrown)
    }

    @Test
    fun `cancellation from the thumbnail write propagates unchanged on both paths`() = runTest(dispatcher) {
        val byIdCe = CancellationException("thumb-ce-by-id")
        val refCe = CancellationException("thumb-ce-ref")
        coEvery { store.writeThumb(any<Long>(), any()) } throws byIdCe
        coEvery { store.writeThumb(any<StorageRef>(), any()) } throws refCe

        val thrownById = try {
            sut.writeThumb(42L, byteArrayOf(1))
            null
        } catch (e: Throwable) {
            e
        }
        val thrownRef = try {
            sut.writeThumb(ref, byteArrayOf(1))
            null
        } catch (e: Throwable) {
            e
        }

        assertSame(byIdCe, thrownById)
        assertSame(refCe, thrownRef)
    }
}

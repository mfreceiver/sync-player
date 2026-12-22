package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.clearMediaForStorageReset
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.volume.FileStat
import cn.vectory.syncplayer.storage.volume.MediaVolume
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import cn.vectory.syncplayer.storage.SpaceResult
import cn.vectory.syncplayer.storage.VolumeTarget
import cn.vectory.syncplayer.sync.DualVolumeSyncStoragePort
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResetRemovalContractTest {
    private val dispatcher = StandardTestDispatcher()
    private val database = mockk<AppDatabase>()
    private val store = mockk<MediaFileStore>()
    private val datasets = mockk<StorageDatasetDao>()
    private val registry = mockk<MediaVolumeRegistry>()
    private val external = mockk<MediaVolume>()
    private val externalId = "external:card"
    private val datasetRoot = MediaPaths.externalRootRel("dataset")
    private val mutex = Mutex()
    private var mounted = true
    private val repository = mockk<VideoRepository>()
    private val port = DualVolumeSyncStoragePort(
        Lazy { store }, registry, repository, datasets, mockk(relaxed = true), dispatcher, VolumeReadiness(), context = mockk()
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(AppDatabase::clearMediaForStorageReset)
        coEvery { database.clearMediaForStorageReset() } coAnswers { check(mutex.isLocked) }
        coEvery { repository.getDistinctVolumeIds() } returns setOf(VOLUME_ID_INTERNAL, externalId)
        every { registry.resolve(VOLUME_ID_INTERNAL) } returns mockk()
        every { registry.resolve(externalId) } answers { external.takeIf { mounted } }
        every { registry.isAvailable(VOLUME_ID_INTERNAL) } returns true
        every { registry.isAvailable(externalId) } answers { mounted }
        coEvery { datasets.get() } returns mockk { every { datasetId } returns "dataset" }
        coEvery { store.deleteAllMedia() } returns (2 to 0)
        // 本组测试模拟预检时两卷均已登记，卸载仅发生在实际清理阶段。
        every { registry.defaultWriteTarget() } returns VolumeTarget(VOLUME_ID_INTERNAL)
        every { registry.registeredVolumeIds() } returns listOf(VOLUME_ID_INTERNAL, externalId)
        coEvery { store.totalSpace(any()) } returns 2_000_000L
        coEvery { store.space(VolumeTarget(externalId)) } returns SpaceResult.Available(1_000_000L)
        coEvery { store.space(VolumeTarget(VOLUME_ID_INTERNAL)) } returns SpaceResult.Available(1_000_000L)
    }

    @After
    fun tearDown() {
        unmockkStatic(AppDatabase::clearMediaForStorageReset)
        Dispatchers.resetMain()
    }

    private fun vm() = StorageManagementViewModel(
        mockk(relaxed = true),
        mockk { coEvery { getTotalItemCount() } returns 2 },
        database,
        mockk {
            every { progress } returns MutableStateFlow(SyncProgress())
            every { storageOperationMutex } returns mutex
        },
        dispatcher,
        port,
    )

    @Test
    fun missingDatasetKeepsTables() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        coEvery { datasets.get() } returns null

        vm.resetStorage()
        advanceUntilIdle()

        coVerify(exactly = 0) { store.deleteAllMedia(); database.clearMediaForStorageReset() }
        verify(exactly = 0) { external.listOwned(any()) }
    }

    @Test
    fun unplugAfterPreflightKeepsTables() = runTest(dispatcher) {
        val vm = vm()
        advanceUntilIdle()
        assertTrue(vm.state.value.volumes.size == 2)
        assertTrue(vm.state.value.canReset)
        coEvery { store.deleteAllMedia() } coAnswers {
            mounted = false
            0 to 0
        }

        vm.resetStorage()
        advanceUntilIdle()

        coVerify(exactly = 1) { store.deleteAllMedia() }
        verify(exactly = 0) { external.listOwned(any()) }
        coVerify(exactly = 0) { database.clearMediaForStorageReset() }
    }

    @Test
    fun partialSecondVolumeKeepsTables() = runTest(dispatcher) {
        every { external.listOwned(datasetRoot) } returns null
        every { external.strictStat(datasetRoot) } returns FileStat.IoError("unknown")
        val vm = vm()
        advanceUntilIdle()

        vm.resetStorage()
        advanceUntilIdle()

        coVerify(exactly = 1) { store.deleteAllMedia() }
        verify(exactly = 1) { external.listOwned(datasetRoot) }
        coVerify(exactly = 0) { database.clearMediaForStorageReset() }
    }

    @Test
    fun unplugDuringEnumerationCannotCertifyEmptyDataset() = runTest(dispatcher) {
        every { external.listOwned(datasetRoot) } answers {
            mounted = false
            emptyList()
        }
        val vm = vm()
        advanceUntilIdle()

        vm.resetStorage()
        advanceUntilIdle()

        verify(exactly = 1) { external.listOwned(datasetRoot) }
        coVerify(exactly = 0) { database.clearMediaForStorageReset() }
    }

    @Test
    fun strictlyMissingDatasetDirectoryCertifiesEmptyOnlineVolume() = runTest(dispatcher) {
        every { external.listOwned(datasetRoot) } returns null
        every { external.strictStat(datasetRoot) } returns FileStat.Missing
        val vm = vm()
        advanceUntilIdle()

        vm.resetStorage()
        advanceUntilIdle()

        verify(exactly = 1) { external.strictStat(datasetRoot) }
        coVerify(exactly = 1) { database.clearMediaForStorageReset() }
    }

    @Test
    fun allVolumesCompleteClearsOnce() = runTest(dispatcher) {
        every { external.listOwned(datasetRoot) } returns emptyList()
        val vm = vm()
        advanceUntilIdle()

        vm.resetStorage()
        advanceUntilIdle()

        coVerify(exactly = 1) { store.deleteAllMedia(); database.clearMediaForStorageReset() }
        verify(exactly = 1) { external.listOwned(datasetRoot) }
    }
}

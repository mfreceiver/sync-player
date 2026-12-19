package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.volume.FileStat
import cn.vectory.syncplayer.storage.volume.MediaVolume
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import cn.vectory.syncplayer.sync.DualVolumeSyncStoragePort
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OrphanRebuildContractTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<VideoRepository>()
    private val store = mockk<MediaFileStore>()
    private val volume = mockk<MediaVolume>()
    private val registry = mockk<MediaVolumeRegistry>()
    private val datasets = mockk<StorageDatasetDao>()
    private val mutex = Mutex()
    private val port = DualVolumeSyncStoragePort(
        Lazy { store }, registry, repository, datasets, mockk(), dispatcher, VolumeReadiness(), context = mockk()
    )
    private val row = VideoItemEntity(id = 9, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)
    private val mediaPath = MediaPaths.mediaRelPath(row.id)
    private val thumbPath = MediaPaths.thumbRelPath(row.id)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { registry.resolve(any()) } returns volume
        every { volume.strictStat(any()) } answers {
            check(mutex.isLocked)
            FileStat.Missing
        }
        coEvery { repository.deleteMediaRecord(row.id) } coAnswers { check(mutex.isLocked) }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun startDiscovery(record: VideoItemEntity = row): MetadataRebuildViewModel {
        coEvery { repository.getAll() } returns listOf(record)
        coEvery { repository.getById(record.id) } returns record
        val vm = MetadataRebuildViewModel(
            repository, mockk(), mockk(), mockk { every { storageOperationMutex } returns mutex },
            port, mockk(relaxed = true), dispatcher,
        )
        vm.discover()
        return vm
    }

    private fun verifyNoDeletes() {
        coVerify(exactly = 0) { store.deleteRef(any()); store.deleteThumb(any<StorageRef>()); repository.deleteMediaRecord(any()) }
    }

    @Test
    fun unknownDuringDiscoveryDiscardsEarlierCandidates() = runTest(dispatcher) {
        val vm = startDiscovery()
        val second = row.copy(id = 10)
        coEvery { repository.getAll() } returns listOf(row, second)
        coEvery { repository.getById(second.id) } returns second
        every { volume.strictStat(MediaPaths.mediaRelPath(second.id)) } returns FileStat.IoError("unknown")

        advanceUntilIdle()

        assertNull(vm.discoveryResult.value)
        verify(exactly = 2) { volume.strictStat(any()) }
        verifyNoDeletes()
    }

    @Test
    fun repairedPlainIsSkipped() = runTest(dispatcher) {
        val vm = startDiscovery()
        advanceUntilIdle()
        assertEquals(1, vm.discoveryResult.value!!.orphanedRecords.size)
        every { volume.strictStat(mediaPath) } returns FileStat.Exists(row.fileSize)

        vm.startRebuild()
        advanceUntilIdle()

        assertNull(vm.cleanupSummary.value)
        verifyNoDeletes()
    }

    @Test
    fun changedGenerationIsSkipped() = runTest(dispatcher) {
        val external = row.copy(volumeId = "external:card", storageFormat = "CTR_V2", iv = ByteArray(8), generation = "old")
        coEvery { datasets.get() } returns mockk { every { datasetId } returns "dataset" }
        val vm = startDiscovery(external)
        advanceUntilIdle()
        assertEquals(1, vm.discoveryResult.value!!.orphanedRecords.size)
        coEvery { repository.getById(row.id) } returns external.copy(generation = "new")

        vm.startRebuild()
        advanceUntilIdle()

        assertNull(vm.cleanupSummary.value)
        verify(exactly = 1) { volume.strictStat(any()) }
        verifyNoDeletes()
    }

    @Test
    fun unknownRetainsRow() = runTest(dispatcher) {
        val vm = startDiscovery()
        advanceUntilIdle()
        every { volume.strictStat(mediaPath) } returns FileStat.IoError("unknown")

        vm.startRebuild()
        advanceUntilIdle()

        assertEquals(1, vm.cleanupSummary.value?.failed)
        verifyNoDeletes()
    }

    @Test
    fun stillMissingRemovesOnlyMetadataAndThumb() = runTest(dispatcher) {
        val vm = startDiscovery()
        advanceUntilIdle()
        every { volume.strictStat(thumbPath) } returns FileStat.Exists(2)
        coEvery { store.deleteThumb(any<StorageRef>()) } returns true

        vm.startRebuild()
        advanceUntilIdle()

        coVerify(exactly = 0) { store.deleteRef(any()) }
        coVerify(exactly = 1) { store.deleteThumb(any<StorageRef>()); repository.deleteMediaRecord(row.id) }
    }

    @Test
    fun failedThumbnailRetainsRow() = runTest(dispatcher) {
        val vm = startDiscovery()
        advanceUntilIdle()
        every { volume.strictStat(thumbPath) } returnsMany listOf(FileStat.Exists(2), FileStat.IoError("unknown"))
        coEvery { store.deleteThumb(any<StorageRef>()) } returns false

        vm.startRebuild()
        advanceUntilIdle()

        assertEquals(1, vm.cleanupSummary.value?.failed)
        coVerify(exactly = 1) { store.deleteThumb(any<StorageRef>()) }
        coVerify(exactly = 0) { store.deleteRef(any()); repository.deleteMediaRecord(any()) }
    }
}

package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.browser.DeleteMediaResult
import cn.vectory.syncplayer.browser.FileOperationsUseCase
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageRef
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemovalRoutingTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<VideoRepository>()
    private val store = mockk<MediaFileStore>()
    private val internal = mockk<MediaVolume>()
    private val registry = mockk<MediaVolumeRegistry>()
    private val datasets = mockk<StorageDatasetDao>()
    private val port = DualVolumeSyncStoragePort(
        Lazy { store }, registry, repository, datasets, mockk(), dispatcher, VolumeReadiness(), context = mockk()
    )
    private val row = VideoItemEntity(id = 7, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10)

    private fun browser() = FileOperationsUseCase(
        repository, mockk(),
        mockk { coEvery { getAllBasePaths() } returns emptyList() },
        SyncConfigurationWrites,
        mockk { every { storageOperationMutex } returns Mutex() },
        port, mockk(), dispatcher,
    )

    @Test
    fun historicalPlainDeletesInternalOnce() = runTest(dispatcher) {
        coEvery { repository.getById(row.id) } returns row
        every { registry.resolve(VOLUME_ID_INTERNAL) } returns internal
        every { internal.strictStat(MediaPaths.mediaRelPath(row.id)) } returns FileStat.Exists(row.fileSize)
        every { internal.strictStat(MediaPaths.thumbRelPath(row.id)) } returns FileStat.Missing
        coEvery { store.deleteRef(StorageRef.internal(row.id, row.fileSize)) } returns true
        coEvery { repository.deleteMediaRecord(row.id) } returns Unit

        assertTrue(browser().deleteMediaById(row.id) is DeleteMediaResult.Success)
        coVerify(exactly = 1) { store.deleteRef(any()) }
        coVerify(exactly = 1) { repository.deleteMediaRecord(row.id) }
    }

    @Test
    fun invalidExternalNeverFallsBack() = runTest(dispatcher) {
        coEvery { datasets.get() } returns mockk { every { datasetId } returns "dataset" }
        val external = row.copy(volumeId = "external:abc", storageFormat = "CTR_V2")
        val invalidRows = listOf(
            external.copy(storageFormat = "UNKNOWN"),
            external.copy(generation = "gen"),
            external.copy(iv = ByteArray(8)),
            external.copy(storageState = "PENDING", generation = "gen"),
        )
        val browser = browser()
        for (invalid in invalidRows) {
            coEvery { repository.getById(row.id) } returns invalid
            assertEquals(MediaProbeState.IO_ERROR, port.probeFinalized(row.id, row.fileSize))
            val outcome = browser.deleteMediaById(row.id) as DeleteMediaResult.Failed
            assertEquals(SyncErrorCode.STORAGE_ERROR, outcome.error.code)
        }
        verify(exactly = 0) { registry.resolve(any()) }
        coVerify(exactly = 0) { store.delete(any<Long>()); store.deleteRef(any()); repository.deleteMediaRecord(any()) }
    }

    @Test
    fun pendingAndNoRowNeverTouchFiles() = runTest(dispatcher) {
        coEvery { repository.getById(row.id) } returnsMany listOf(row.copy(storageState = "PENDING"), null)
        every { registry.resolve(VOLUME_ID_INTERNAL) } returns internal

        assertEquals(DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR), port.removeLocalFiles(row.id, RemovalIntent.LocalCopy))
        assertEquals(DeleteOutcome.NoRow, port.removeLocalFiles(row.id, RemovalIntent.LocalCopy))
        verify(exactly = 0) { internal.strictStat(any()) }
        coVerify(exactly = 0) { store.deleteRef(any()); store.deleteThumb(any<StorageRef>()) }
    }

    @Test
    fun legacyPortRejectsExternalRowsWithoutTouchingTheStore() = runTest(dispatcher) {
        val external = row.copy(
            volumeId = "external:abc", storageFormat = "CTR_V2", generation = "a".repeat(32), iv = ByteArray(8)
        )
        val rejected = listOf(
            external,
            external.copy(storageState = "PENDING", generation = null, iv = null),
        )
        val legacy = LegacySyncStoragePort(Lazy { store }, repository, ioDispatcher = dispatcher)
        for (invalid in rejected) {
            coEvery { repository.getById(row.id) } returns invalid
            assertEquals(MediaProbeState.IO_ERROR, legacy.probeFinalized(row.id, row.fileSize))
            assertTrue(legacy.removeLocalFiles(row.id, RemovalIntent.LocalCopy) is DeleteOutcome.Failed)
            assertEquals(false, legacy.deleteMedia(row.id))
            assertEquals(false, legacy.deleteThumb(row.id))
        }
        coVerify(exactly = 0) {
            store.delete(any<Long>()); store.deleteThumb(any<Long>()); store.deleteRef(any())
            repository.deleteMediaRecord(any())
        }
    }

    @Test
    fun legacyPortWithoutRepositoryFailsClosedWithoutTouchingTheStore() = runTest(dispatcher) {
        coEvery { repository.getById(row.id) } returns row
        val legacy = LegacySyncStoragePort(Lazy { store }, null, ioDispatcher = dispatcher)

        assertEquals(RefResolution.Invalid(SyncErrorCode.DATABASE_ERROR), legacy.resolveRemovalRef(row.id))
        assertEquals(DeleteOutcome.Failed(SyncErrorCode.DATABASE_ERROR), legacy.removeLocalFiles(row.id, RemovalIntent.LocalCopy))
        assertEquals(MediaProbeState.IO_ERROR, legacy.probeFinalized(row.id, row.fileSize))
        coVerify(exactly = 0) { repository.getById(any()); store.delete(any<Long>()); store.deleteRef(any()) }
    }

    @Test
    fun directorySymlinkInsideTheDatasetIsNotFollowedByReset() = runTest(dispatcher) {
        coEvery { datasets.get() } returns mockk { every { datasetId } returns "dataset" }
        every { registry.resolve("external:abc") } returns internal
        every { registry.isAvailable("external:abc") } returns true
        val datasetDir = MediaPaths.externalRootRel("dataset")
        every { internal.listOwned(datasetDir) } returns listOf("link")
        every { internal.strictStat("$datasetDir/link") } returns FileStat.IoError("not-regular")
        // A following implementation would recurse here; listOwned refuses for non-directories.
        every { internal.listOwned("$datasetDir/link") } returns null

        val result = port.removeOwned("external:abc", "dataset")

        assertEquals(OwnedRemovalResult.Partial(0, 1), result)
        verify(exactly = 0) { internal.delete(any()) }
    }

    @Test
    fun resetCountsOnlyFilesAsDeleted() = runTest(dispatcher) {
        coEvery { datasets.get() } returns mockk { every { datasetId } returns "dataset" }
        every { registry.resolve("external:abc") } returns internal
        every { registry.isAvailable("external:abc") } returns true
        val datasetDir = MediaPaths.externalRootRel("dataset")
        every { internal.listOwned(datasetDir) } returns listOf("1", "thumbs")
        every { internal.listOwned("$datasetDir/1") } returns listOf("7.enc")
        every { internal.listOwned("$datasetDir/thumbs") } returns emptyList()
        every { internal.strictStat("$datasetDir/1") } returns FileStat.IoError("not-regular")
        every { internal.strictStat("$datasetDir/thumbs") } returns FileStat.IoError("not-regular")
        every { internal.strictStat("$datasetDir/1/7.enc") } returns FileStat.Exists(10)
        every { internal.delete(any()) } returns true
        // Exists on the classification pass, Missing on the post-delete verification pass.
        every { internal.strictStat("$datasetDir/1/7.enc") } returns FileStat.Exists(10) andThen FileStat.Missing

        assertEquals(OwnedRemovalResult.Complete(1), port.removeOwned("external:abc", "dataset"))
        verify(exactly = 3) { internal.delete(any()) }
    }

    @Test
    fun probeCancellationPropagates() = runTest(dispatcher) {
        val cancellation = CancellationException()
        coEvery { repository.getById(row.id) } returns row
        every { registry.resolve(VOLUME_ID_INTERNAL) } returns internal
        every { internal.strictStat(any()) } throws cancellation

        val caught = runCatching { browser().deleteMediaById(row.id) }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        coVerify(exactly = 0) { store.deleteRef(any()); repository.deleteMediaRecord(any()) }
    }
}

package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class StaleGenerationSweeperTest {
    @get:Rule val folder = TemporaryFolder()

    private val registry = mockk<MediaVolumeRegistry> {
        every { registeredVolumeIds() } returns listOf("internal", "external:test")
        every { externalRoot("external:test") } answers { folder.root }
    }
    private val dao = mockk<VideoItemDao>()

    private fun write(path: String) = File(folder.root, path).apply {
        parentFile?.mkdirs()
        writeBytes(byteArrayOf(1))
    }

    @Test
    fun `sweeps old bodies thumbnails and orphan finals and abandoned tmp while protecting referenced generation`() = runTest {
        val current = MediaPaths.externalMediaRelPath("dataset", 1, "a".repeat(32))
        val old = MediaPaths.externalMediaRelPath("dataset", 1, "b".repeat(32))
        val thumb = MediaPaths.externalThumbRelPath("dataset", 1, "b".repeat(32))
        val orphan = MediaPaths.externalMediaRelPath("dataset", 2, "c".repeat(32))
        val wrongBucket = write("userdata-v2/dataset/1/" + File(orphan).name)
        val retained = listOf(write(current), write("$current.tmp"), wrongBucket)
        val stale = listOf(write(old), write(thumb), write(orphan), write("$old.tmp"))
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            VideoItemDao.StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), null, 1)
        )

        StaleGenerationSweeper(registry, DatasetIdSource { "dataset" }, dao, StandardTestDispatcher(testScheduler)).sweep()

        assertTrue(retained.all(File::exists))
        assertTrue(stale.none(File::exists))
        coVerify(exactly = 1) { dao.getStorageByIds(match { it.toSet() == setOf(1L, 2L) }) }
    }

    @Test
    fun `invalid directory listing preserves all finals on the volume`() = runTest {
        val stale = write(MediaPaths.externalMediaRelPath("dataset", 1, "a".repeat(32)))
        write("userdata-v2/dataset/thumbs")
        StaleGenerationSweeper(registry, DatasetIdSource { "dataset" }, dao, StandardTestDispatcher(testScheduler)).sweep()

        assertTrue(stale.exists())
        coVerify(exactly = 0) { dao.getStorageByIds(any()) }
    }

    @Test
    fun `database failure preserves finals and cancellation propagates`() = runTest {
        val stale = write(MediaPaths.externalMediaRelPath("dataset", 1, "a".repeat(32)))
        val sweeper = StaleGenerationSweeper(registry, DatasetIdSource { "dataset" }, dao, StandardTestDispatcher(testScheduler))
        coEvery { dao.getStorageByIds(any()) } throws IOException()
        sweeper.sweep()
        assertTrue(stale.exists())

        coEvery { dao.getStorageByIds(any()) } throws CancellationException()
        val error = runCatching { sweeper.sweep() }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(stale.exists())
    }
}

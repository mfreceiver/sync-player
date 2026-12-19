package cn.vectory.syncplayer.data.repository

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.storage.VolumeIds
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRepositoryVolumeIdsTest {
    @Test
    fun distinctVolumeIdsDelegatesToDaoAndReturnsUniqueIds() = runTest {
        val internal = VolumeIds.INTERNAL
        val external = VolumeIds.external("card")
        val dao = mockk<VideoItemDao> {
            coEvery { getDistinctVolumeIds() } returns listOf(internal, external, external)
        }
        val repository = VideoRepository(dao, mockk())

        assertEquals(setOf(internal, external), repository.getDistinctVolumeIds())
        coVerify(exactly = 1) { dao.getDistinctVolumeIds() }
        coVerify(exactly = 0) { dao.getAll() }
    }
}

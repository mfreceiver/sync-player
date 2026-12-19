package cn.vectory.syncplayer.player

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.VideoQueue
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelSavedStateTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
    private val videoQueue = mockk<VideoQueue>()
    private val playbackUndo = mockk<PlaybackUndo>(relaxed = true)
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { videoQueue.consumeIds(any()) } returns emptyList()
        coEvery { userPrefs.getVolumeBalance() } returns false
        coEvery { userPrefs.getQuickRecycle() } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `saved video ids restore the queue without querying all ids`() = runTest {
        val viewModel = PlayerViewModel(
            savedStateHandle = SavedStateHandle(mapOf("videoIds" to "1,2,3")),
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            userPrefs = userPrefs,
            videoQueue = videoQueue,
            playbackUndo = playbackUndo,
            ioDispatcher = testDispatcher,
        )

        advanceUntilIdle()

        assertEquals(listOf(1L, 2L, 3L), viewModel.allVideoIds.value)
        coVerify(exactly = 0) { videoRepository.getAllIdsSorted() }
    }

    @Test
    fun `currentExitMediaId returns fallback before load and active video id after switch`() = runTest {
        coEvery { videoRepository.getById(2L) } returns VideoItemEntity(
            id = 2L,
            relativePath = "v2.mp4",
            fileName = "v2.mp4",
            fileSize = 1024L,
        )
        coEvery { playbackRepository.getByVideoId(2L) } returns null

        val viewModel = PlayerViewModel(
            savedStateHandle = SavedStateHandle(mapOf("videoIds" to "1,2,3")),
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            userPrefs = userPrefs,
            videoQueue = videoQueue,
            playbackUndo = playbackUndo,
            ioDispatcher = testDispatcher,
        )

        assertEquals(1L, viewModel.currentExitMediaId(fallbackId = 1L))
        assertEquals(null, viewModel.currentExitMediaItem())

        viewModel.loadVideo(2L)
        advanceUntilIdle()

        assertEquals(2L, viewModel.currentExitMediaId(fallbackId = 1L))
        assertEquals("v2.mp4", viewModel.currentExitMediaItem()?.fileName)
        assertEquals(1024L, viewModel.currentExitMediaItem()?.fileSize)
    }
}

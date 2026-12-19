package cn.vectory.syncplayer.imageviewer

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.ImageQueue
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import io.mockk.coEvery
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
class ImageViewerViewModelSavedStateTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val imageQueue = mockk<ImageQueue>()
    private val playbackUndo = mockk<PlaybackUndo>(relaxed = true)
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { imageQueue.consumeIds(any()) } returns emptyList()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `saved image ids restore the queue`() = runTest {
        val viewModel = ImageViewerViewModel(
            savedStateHandle = SavedStateHandle(mapOf("imageIds" to "4,5,6")),
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            imageQueue = imageQueue,
            playbackUndo = playbackUndo,
        )

        advanceUntilIdle()

        assertEquals(listOf(4L, 5L, 6L), viewModel.allImageIds.value)
    }

    @Test
    fun `currentExitMediaId returns fallback initially and active image id immediately on loadImage`() = runTest {
        coEvery { videoRepository.getById(6L) } returns VideoItemEntity(
            id = 6L,
            relativePath = "img6.jpg",
            fileName = "img6.jpg",
            fileSize = 512L,
        )
        coEvery { playbackRepository.getByVideoId(6L) } returns null

        val viewModel = ImageViewerViewModel(
            savedStateHandle = SavedStateHandle(mapOf("imageIds" to "4,5,6")),
            videoRepository = videoRepository,
            playbackRepository = playbackRepository,
            imageQueue = imageQueue,
            playbackUndo = playbackUndo,
        )

        assertEquals(4L, viewModel.currentExitMediaId(fallbackId = 4L))
        assertEquals(null, viewModel.currentExitMediaItem())

        viewModel.loadImage(6L)
        // loadRequest updates synchronously before coroutine finishes; currentImage is cleared
        // so stale metadata is never exposed.
        assertEquals(6L, viewModel.currentExitMediaId(fallbackId = 4L))
        assertEquals(null, viewModel.currentExitMediaItem())

        advanceUntilIdle()
        assertEquals(6L, viewModel.currentExitMediaId(fallbackId = 4L))
        assertEquals("img6.jpg", viewModel.currentExitMediaItem()?.fileName)
        assertEquals(512L, viewModel.currentExitMediaItem()?.fileSize)
    }
}

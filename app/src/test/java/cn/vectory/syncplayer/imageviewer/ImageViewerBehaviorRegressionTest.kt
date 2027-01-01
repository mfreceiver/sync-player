package cn.vectory.syncplayer.imageviewer

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import cn.vectory.syncplayer.playback.queue.ImageQueue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageViewerBehaviorRegressionTest {
    private val videos = mockk<VideoRepository>(relaxed = true)
    private val playback = mockk<PlaybackRepository>(relaxed = true)
    private val queue = mockk<ImageQueue>()
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { queue.consumeIds(any()) } returns emptyList()
        coEvery { videos.getById(1L) } returns VideoItemEntity(
            id = 1L, relativePath = "image.jpg", fileName = "image.jpg", fileSize = 1L,
        )
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `decode success saves once and metadata load preserves overlay until expiry`() = runTest {
        val vm = ImageViewerViewModel(
            SavedStateHandle(), videos, playback, queue, mockk<PlaybackUndo>(relaxed = true), dispatcher,
        )
        vm.showOverlay(ImageOverlay.Next)
        vm.loadImage(1L)
        runCurrent()
        assertEquals(ImageOverlay.Next, vm.uiState.value.currentOverlay)
        coVerify(exactly = 0) { playback.saveProgress(any(), any(), any()) }
        val request = requireNotNull(vm.uiState.value.loadRequest)
        vm.completeImageLoad(request, true)
        vm.completeImageLoad(request, true)
        runCurrent()
        coVerify(exactly = 1) { playback.saveProgress(1L, 1L, 1L) }
        advanceTimeBy(749L)
        runCurrent()
        assertEquals(ImageOverlay.Next, vm.uiState.value.currentOverlay)
        advanceTimeBy(1L)
        runCurrent()
        assertNull(vm.uiState.value.currentOverlay)
    }
}

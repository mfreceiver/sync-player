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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageViewerWindowViewModelTest {
    private val videos = mockk<VideoRepository>(relaxed = true)
    private val playback = mockk<PlaybackRepository>(relaxed = true)
    private val queue = mockk<ImageQueue>()
    private val undo = mockk<PlaybackUndo>(relaxed = true)
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { queue.consumeIds(any()) } returns listOf(1L, 2L, 3L)
        coEvery { videos.getById(any()) } coAnswers {
            val id = firstArg<Long>()
            VideoItemEntity(id = id, relativePath = "image.jpg", fileName = "image.jpg", fileSize = 1L)
        }
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm() = ImageViewerViewModel(SavedStateHandle(), videos, playback, queue, undo, dispatcher)

    private fun turn(vm: ImageViewerViewModel, direction: PageDirection): Boolean {
        val window = requireNotNull(vm.window.value)
        val target = requireNotNull(window.slot(direction))
        return vm.commitTurn(PageTransition(1L, window.current.key, target.key, window.revision, direction))
    }

    @Test fun `prefetch only reads metadata and turn retains slot identity and queue revision`() = runTest {
        val vm = vm()
        vm.showOverlay(ImageOverlay.Next)
        vm.loadImage(1L)
        runCurrent()
        val before = requireNotNull(vm.window.value)
        val next = requireNotNull(before.next)
        assertEquals(ImageOverlay.Next, vm.uiState.value.currentOverlay)
        coVerify(exactly = 0) { playback.getByVideoId(2L) }
        coVerify(exactly = 0) { playback.saveProgress(any(), any(), any()) }
        val decode = requireNotNull(vm.beginDecode(next.key, 100, 100, ImageRequestKind.Full))
        assertTrue(vm.completeDecode(decode, true, null))
        assertTrue(turn(vm, PageDirection.Next))
        val after = requireNotNull(vm.window.value)
        assertEquals(before.revision, after.revision)
        assertEquals(next.key, after.current.key)
        assertEquals(DecodeState.Ready, after.current.decode)
        assertEquals(before.current.key, after.previous?.key)
        assertEquals(2L, vm.currentExitMediaId(1L))
        assertEquals(ImageLoadStatus.READY, vm.uiState.value.loadStatus)
        runCurrent()
        coVerify(exactly = 1) { playback.saveProgress(2L, 1L, 1L) }
    }

    @Test fun `thumbnail cannot change full decode and old callbacks cannot change current page`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { videos.getById(1L) } coAnswers { gate.await(); null }
        val vm = vm()
        vm.loadImage(1L)
        runCurrent()
        val first = requireNotNull(vm.window.value).current.key
        val full = requireNotNull(vm.beginDecode(first, 100, 100, ImageRequestKind.Full))
        val thumb = requireNotNull(vm.beginDecode(first, 20, 20, ImageRequestKind.Thumbnail))
        assertTrue(vm.completeDecode(thumb, false, null))
        assertEquals(full, vm.window.value?.current?.decodeKey)
        assertEquals(DecodeState.Loading, vm.window.value?.current?.decode)
        assertTrue(turn(vm, PageDirection.Next))
        assertTrue(turn(vm, PageDirection.Next))
        gate.complete(Unit)
        runCurrent()
        assertFalse(vm.completeDecode(full, true, null))
        assertEquals(3L, vm.uiState.value.currentImage?.id)
    }

    @Test fun `failed page stays navigable and retry reloads it`() = runTest {
        coEvery { videos.getById(1L) } returnsMany listOf(null, VideoItemEntity(
            id = 1L, relativePath = "image.jpg", fileName = "image.jpg", fileSize = 1L,
        ))
        val vm = vm()
        vm.loadImage(1L)
        runCurrent()
        assertEquals(MetadataState.Failed, vm.window.value?.current?.metadata)
        assertEquals(ImageLoadStatus.FAILED, vm.uiState.value.loadStatus)
        assertTrue(turn(vm, PageDirection.Next))
        runCurrent()
        assertEquals(2L, vm.uiState.value.currentImage?.id)
        assertTrue(turn(vm, PageDirection.Previous))
        assertEquals(ImageLoadStatus.FAILED, vm.uiState.value.loadStatus)
        vm.retryImage()
        advanceUntilIdle()
        assertEquals(MetadataState.Ready, vm.window.value?.current?.metadata)
    }

    @Test fun `record failure never turns ready image into failed`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { playback.getByVideoId(1L) } coAnswers {
            gate.await()
            error("record error")
        }
        val vm = vm()
        vm.loadImage(1L)
        runCurrent()
        val key = requireNotNull(vm.window.value?.current?.key)
        val decode = requireNotNull(vm.beginDecode(key, 100, 100, ImageRequestKind.Full))
        assertTrue(vm.completeDecode(decode, true, null))
        assertEquals(ImageLoadStatus.READY, vm.uiState.value.loadStatus)
        gate.complete(Unit)
        runCurrent()
        assertEquals(decode, vm.window.value?.current?.decodeKey)
        assertEquals(ImageLoadStatus.READY, vm.uiState.value.loadStatus)
        coVerify(exactly = 1) { playback.saveProgress(1L, 1L, 1L) }
    }

    @Test fun `duplicate id queue keeps first occurrence neighbors after rotation`() = runTest {
        every { queue.consumeIds(any()) } returns listOf(1L, 2L, 3L, 2L)
        val vm = vm()
        vm.loadImage(3L)
        runCurrent()
        assertTrue(turn(vm, PageDirection.Previous))
        val window = requireNotNull(vm.window.value)
        assertEquals(2L, window.current.key.imageId)
        assertEquals(1L, window.previous?.key?.imageId)
        assertEquals(3L, window.next?.key?.imageId)
        assertFalse(
            vm.commitTurn(
                PageTransition(
                    99L,
                    window.current.key,
                    requireNotNull(window.next).key,
                    window.revision,
                    PageDirection.Previous,
                ),
            ),
        )
    }

    @Test fun `evicting neighbor cancels metadata job while promoted slot finishes`() = runTest {
        val evictedGate = CompletableDeferred<Unit>()
        val promotedGate = CompletableDeferred<Unit>()
        var evictedCancelled = false
        coEvery { videos.getById(1L) } coAnswers {
            try {
                evictedGate.await()
                VideoItemEntity(id = 1L, relativePath = "1.jpg", fileName = "1.jpg", fileSize = 1L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                evictedCancelled = true
                throw e
            }
        }
        coEvery { videos.getById(3L) } coAnswers {
            promotedGate.await()
            VideoItemEntity(id = 3L, relativePath = "3.jpg", fileName = "3.jpg", fileSize = 1L)
        }
        val vm = vm()
        vm.loadImage(2L)
        runCurrent()
        assertTrue(turn(vm, PageDirection.Next))
        runCurrent()
        assertTrue(evictedCancelled)
        promotedGate.complete(Unit)
        runCurrent()
        assertEquals(MetadataState.Ready, vm.window.value?.current?.metadata)
    }
}

package cn.vectory.syncplayer.imageviewer

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.ImageQueue
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import cn.vectory.syncplayer.playback.actions.UndoResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for [ImageViewerViewModel.toggleTrashed] focusing on the 3rd-round review
 * (FAIL 7.6) contract:
 *
 * 1. The [onSuccess] callback receives the FIXED image id captured at call time — even when
 *    the user has already switched to another image by the time the toggle completes.
 * 2. The playback-record refresh launched after the toggle only updates `state.playbackRecord`
 *    if the user is still on the SAME image — switching to another image before the refresh
 *    completes will NOT overwrite the new item's record.
 *
 * Mirrors [cn.vectory.syncplayer.player.PlayerViewModelToggleTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ImageViewerViewModelToggleTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val imageQueue = mockk<ImageQueue>()
    private val playbackUndo = mockk<PlaybackUndo>(relaxed = true)
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        every { imageQueue.consumeIds(any()) } returns emptyList()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun imageEntity(id: Long) = VideoItemEntity(
        id = id,
        relativePath = "image$id.jpg",
        fileName = "image$id.jpg",
        fileSize = 1000L,
    )

    private fun playbackRecord(id: Long, trashed: Boolean) =
        PlaybackRecordEntity(videoItemId = id, isTrashed = trashed)

    private fun createVm(): ImageViewerViewModel = ImageViewerViewModel(
        savedStateHandle = SavedStateHandle(),
        videoRepository = videoRepository,
        playbackRepository = playbackRepository,
        imageQueue = imageQueue,
        playbackUndo = playbackUndo,
    )

    @Test
    fun `toggleTrashed callback receives the captured imageId, not the current state id`() = runTest {
        val vm = createVm()
        val originalId = 100L
        val nextId = 200L

        coEvery { videoRepository.getById(originalId) } returns imageEntity(originalId)
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, false)
        vm.loadImage(originalId)
        advanceUntilIdle()
        assertEquals(originalId, vm.uiState.value.currentImage?.id)

        val onSuccessSlot = slot<() -> Unit>()
        every {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(onSuccessSlot))
        } returns Unit

        var capturedCallbackId: Long? = null
        vm.toggleTrashed { completedId -> capturedCallbackId = completedId }
        advanceUntilIdle()

        // Switch to nextId BEFORE the toggle completes.
        coEvery { videoRepository.getById(nextId) } returns imageEntity(nextId)
        coEvery { playbackRepository.getByVideoId(nextId) } returns playbackRecord(nextId, false)
        vm.loadImage(nextId)
        advanceUntilIdle()
        assertEquals(nextId, vm.uiState.value.currentImage?.id)

        // Fire the toggle's onSuccess. Lambda was constructed at toggle time → captured imageId=100.
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, true)
        onSuccessSlot.captured.invoke()
        advanceUntilIdle()

        assertEquals(
            "callback must pass the originally-captured imageId, not the current state's id",
            originalId,
            capturedCallbackId,
        )
    }

    @Test
    fun `playback-record refresh does not overwrite the new image when user switched before completion`() = runTest {
        val vm = createVm()
        val originalId = 100L
        val nextId = 200L

        coEvery { videoRepository.getById(originalId) } returns imageEntity(originalId)
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, false)
        vm.loadImage(originalId)
        advanceUntilIdle()

        val onSuccessSlot = slot<() -> Unit>()
        every {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(onSuccessSlot))
        } returns Unit

        vm.toggleTrashed { /* no-op */ }
        advanceUntilIdle()

        // Switch to nextId before onSuccess fires.
        coEvery { videoRepository.getById(nextId) } returns imageEntity(nextId)
        coEvery { playbackRepository.getByVideoId(nextId) } returns playbackRecord(nextId, false)
        vm.loadImage(nextId)
        advanceUntilIdle()
        val nextRecord = vm.uiState.value.playbackRecord
        assertEquals(nextId, nextRecord?.videoItemId)

        // Fire onSuccess; the refresh queries originalId but MUST NOT clobber nextId's record.
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, true)
        onSuccessSlot.captured.invoke()
        advanceUntilIdle()

        val finalRecord = vm.uiState.value.playbackRecord
        assertEquals(
            "playback record must still be nextId's (refresh must not clobber the new image)",
            nextId,
            finalRecord?.videoItemId,
        )
        assertNotEquals(
            "playback record must NOT be originalId's after switching to nextId",
            originalId,
            finalRecord?.videoItemId,
        )
    }

    @Test
    fun `duplicate toggle is rejected until its child completes`() = runTest {
        val id = 100L
        coEvery { videoRepository.getById(id) } returns imageEntity(id)
        val pending = CompletableDeferred<Unit>()
        var calls = 0
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any()) } answers {
            calls++
            val scope = secondArg<CoroutineScope>()
            val callback = fourthArg<() -> Unit>()
            scope.launch { pending.await(); callback() }
            Unit
        }
        val vm = createVm()
        vm.loadImage(id)
        advanceUntilIdle()
        var completed: Long? = null
        assertTrue(vm.toggleTrashed { completed = it })
        assertFalse(vm.toggleTrashed())
        runCurrent()
        assertEquals(1, calls)
        assertNull(completed)
        pending.complete(Unit)
        advanceUntilIdle()
        assertEquals(id, completed)
        assertTrue(vm.toggleTrashed())
        advanceUntilIdle()
        assertEquals(2, calls)
    }

    @Test
    fun `undo success refreshes and nothing to undo preserves current record`() = runTest {
        val id = 100L
        coEvery { videoRepository.getById(id) } returns imageEntity(id)
        coEvery { playbackRepository.getByVideoId(id) } returns playbackRecord(id, true)
        val vm = createVm()
        vm.loadImage(id)
        advanceUntilIdle()
        coEvery { playbackUndo.undo(id) } returns UndoResult.Success
        coEvery { playbackRepository.getByVideoId(id) } returns playbackRecord(id, false)
        assertEquals(UndoResult.Success, vm.undoDelete(id))
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
        coEvery { playbackUndo.undo(200L) } returns UndoResult.NothingToUndo
        assertEquals(UndoResult.NothingToUndo, vm.undoDelete(200L))
        assertEquals(id, vm.uiState.value.playbackRecord?.videoItemId)
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
        coVerify(exactly = 0) { playbackRepository.getByVideoId(200L) }
    }

    @Test
    fun `old refresh cannot overwrite a reloaded image or a successful undo`() = runTest {
        val id = 100L
        coEvery { videoRepository.getById(any()) } answers { imageEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } answers { playbackRecord(firstArg(), false) }
        val vm = createVm()
        vm.loadImage(id)
        advanceUntilIdle()
        val pending = CompletableDeferred<PlaybackRecordEntity?>()
        coEvery { playbackRepository.getByVideoId(id) } coAnswers { pending.await() }
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any()) } answers {
            fourthArg<() -> Unit>().invoke()
        }
        vm.toggleTrashed()
        runCurrent()
        vm.loadImage(200L)
        advanceUntilIdle()
        coEvery { playbackRepository.getByVideoId(id) } returns playbackRecord(id, false)
        vm.loadImage(id)
        advanceUntilIdle()
        coEvery { playbackUndo.undo(id) } returns UndoResult.Success
        assertEquals(UndoResult.Success, vm.undoDelete(id))
        pending.complete(playbackRecord(id, true))
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `undo refresh wins over an earlier pending toggle refresh`() = runTest {
        val id = 100L
        coEvery { videoRepository.getById(id) } returns imageEntity(id)
        coEvery { playbackRepository.getByVideoId(id) } returns playbackRecord(id, false)
        val vm = createVm()
        vm.loadImage(id)
        advanceUntilIdle()
        val pending = CompletableDeferred<PlaybackRecordEntity?>()
        coEvery { playbackRepository.getByVideoId(id) } coAnswers { pending.await() }
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any()) } answers {
            fourthArg<() -> Unit>().invoke()
        }
        vm.toggleTrashed()
        runCurrent()
        coEvery { playbackRepository.getByVideoId(id) } returns playbackRecord(id, false)
        coEvery { playbackUndo.undo(id) } returns UndoResult.Success
        vm.undoDelete(id)
        pending.complete(playbackRecord(id, true))
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `refreshes for different ids do not invalidate each other`() = runTest {
        coEvery { videoRepository.getById(any()) } answers { imageEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } answers { playbackRecord(firstArg(), false) }
        val vm = createVm()
        vm.loadImage(200L)
        advanceUntilIdle()
        val pending = CompletableDeferred<PlaybackRecordEntity?>()
        coEvery { playbackRepository.getByVideoId(200L) } coAnswers { pending.await() }
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any()) } answers {
            fourthArg<() -> Unit>().invoke()
        }
        vm.toggleTrashed()
        runCurrent()
        coEvery { playbackUndo.undo(100L) } returns UndoResult.Success
        vm.undoDelete(100L)
        pending.complete(playbackRecord(200L, true))
        advanceUntilIdle()
        assertEquals(200L, vm.uiState.value.playbackRecord?.videoItemId)
        assertEquals(true, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `unsuccessful toggle does not call success callback`() = runTest {
        coEvery { videoRepository.getById(100L) } returns imageEntity(100L)
        val vm = createVm()
        vm.loadImage(100L)
        advanceUntilIdle()
        var completed = false
        vm.toggleTrashed { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
    }

    @Test
    fun `undo propagates cancellation unchanged`() = runTest {
        val cancellation = CancellationException("cancelled")
        coEvery { playbackUndo.undo(any()) } throws cancellation
        val vm = createVm()
        try {
            vm.undoDelete(100L)
            throw AssertionError("Expected cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancellation, caught)
        }
    }

    @Test
    fun `decode failure retry reloads the same image and discards old callbacks`() = runTest {
        val imageId = 100L
        coEvery { videoRepository.getById(imageId) } returns imageEntity(imageId)
        coEvery { playbackRepository.getByVideoId(imageId) } returns playbackRecord(imageId, false)
        val vm = createVm()

        vm.loadImage(imageId)
        advanceUntilIdle()
        val first = requireNotNull(vm.uiState.value.loadRequest)
        assertEquals(ImageLoadStatus.LOADING, vm.uiState.value.loadStatus)
        vm.completeImageLoad(first, success = false)
        assertEquals(ImageLoadStatus.FAILED, vm.uiState.value.loadStatus)

        vm.retryImage()
        advanceUntilIdle()
        val retry = requireNotNull(vm.uiState.value.loadRequest)
        assertEquals(imageId, retry.imageId)
        assertNotEquals(first.generation, retry.generation)
        vm.completeImageLoad(first, success = false)
        assertEquals(ImageLoadStatus.LOADING, vm.uiState.value.loadStatus)

        vm.completeImageLoad(retry, success = true)
        assertEquals(ImageLoadStatus.READY, vm.uiState.value.loadStatus)
        coVerify(exactly = 2) { videoRepository.getById(imageId) }
    }

    @Test
    fun `missing metadata is retryable and reloads the requested id`() = runTest {
        val imageId = 100L
        coEvery { videoRepository.getById(imageId) } returnsMany listOf(null, imageEntity(imageId))
        val vm = createVm()

        vm.loadImage(imageId)
        advanceUntilIdle()
        assertEquals(ImageLoadStatus.FAILED, vm.uiState.value.loadStatus)
        assertNull(vm.uiState.value.currentImage)

        vm.retryImage()
        advanceUntilIdle()
        assertEquals(ImageLoadStatus.LOADING, vm.uiState.value.loadStatus)
        assertEquals(imageId, vm.uiState.value.currentImage?.id)
    }

    @Test
    fun `toggleTrashed is a no-op when no image is loaded`() = runTest {
        val vm = createVm()
        var capturedCallbackId: Long? = null

        vm.toggleTrashed { capturedCallbackId = it }
        advanceUntilIdle()

        assertNull(capturedCallbackId)
        coVerify(exactly = 0) {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any())
        }
    }
}

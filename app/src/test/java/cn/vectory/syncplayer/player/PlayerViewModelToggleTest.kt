package cn.vectory.syncplayer.player

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.VideoQueue
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for [PlayerViewModel.toggleTrashed] focusing on the 3rd-round review
 * (FAIL 7.6) contract:
 *
 * 1. The [onSuccess] callback receives the FIXED video id captured at call time — even when
 *    the user has already switched to another video by the time the toggle completes. The
 *    caller (PlayerScreen) uses this id as the undo Snackbar's `expectedId`, so a stale
 *    Snackbar can never undo a newer toggle on a different video.
 * 2. The playback-record refresh launched after the toggle only updates `state.playbackRecord`
 *    if the user is still on the SAME video — switching to another video (e.g. double-tap next)
 *    before the refresh completes will NOT overwrite the new item's record.
 *
 * Asserts on ids and state shape only — never on user-facing message text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelToggleTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
    private val videoQueue = mockk<VideoQueue>()
    private val playbackUndo = mockk<PlaybackUndo>(relaxed = true)
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = runTest {
        Dispatchers.setMain(testDispatcher)
        every { videoQueue.consumeIds(any()) } returns emptyList()
        every { videoQueue.getIds() } returns emptyList()
        coEvery { userPrefs.getVolumeBalance() } returns false
        coEvery { userPrefs.getQuickRecycle() } returns true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun videoEntity(id: Long) = VideoItemEntity(
        id = id,
        relativePath = "video$id.mp4",
        fileName = "video$id.mp4",
        fileSize = 1000L,
    )

    private fun playbackRecord(id: Long, trashed: Boolean) =
        PlaybackRecordEntity(videoItemId = id, isTrashed = trashed)

    private fun createVm(): PlayerViewModel = PlayerViewModel(
        savedStateHandle = SavedStateHandle(),
        videoRepository = videoRepository,
        playbackRepository = playbackRepository,
        userPrefs = userPrefs,
        videoQueue = videoQueue,
        playbackUndo = playbackUndo,
        ioDispatcher = testDispatcher,
    )

    @Test
    fun `idle hide hides controls only while playing`() = runTest {
        val vm = createVm()
        runCurrent()
        vm.hideIdleControls()
        assertTrue(vm.uiState.value.showControls)
        vm.setPlaying(true)
        vm.hideIdleControls()
        assertFalse(vm.uiState.value.showControls)
        vm.toggleControls()
        assertTrue(vm.uiState.value.showControls)
    }

    @Test
    fun `toggleTrashed posts Trashed then Restored overlay based on persisted record`() = runTest {
        val vm = createVm()
        val videoId = 100L
        coEvery { videoRepository.getById(videoId) } returns videoEntity(videoId)
        coEvery { playbackRepository.getByVideoId(videoId) } returns playbackRecord(videoId, false)
        vm.loadVideo(videoId)
        advanceUntilIdle()

        val onSuccessSlot = slot<() -> Unit>()
        every {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(onSuccessSlot))
        } returns Unit

        coEvery { playbackRepository.getByVideoId(videoId) } returns playbackRecord(videoId, true)
        vm.toggleTrashed()
        runCurrent()
        onSuccessSlot.captured.invoke()
        runCurrent()
        assertEquals(PlayerOverlay.Trashed, vm.overlayState.value.overlay)

        coEvery { playbackRepository.getByVideoId(videoId) } returns playbackRecord(videoId, false)
        vm.toggleTrashed()
        runCurrent()
        onSuccessSlot.captured.invoke()
        runCurrent()
        assertEquals(PlayerOverlay.Restored, vm.overlayState.value.overlay)
    }

    @Test
    fun `toggleTrashed callback receives the captured videoId, not the current state id`() = runTest {
        val vm = createVm()
        val originalId = 100L
        val nextId = 200L

        // Load originalId first.
        coEvery { videoRepository.getById(originalId) } returns videoEntity(originalId)
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, false)
        vm.loadVideo(originalId)
        advanceUntilIdle()
        assertEquals(originalId, vm.uiState.value.videoItem?.id)

        // Capture the onSuccess lambda that VM passes into performTrashToggleNoGuard.
        val onSuccessSlot = slot<() -> Unit>()
        every {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(onSuccessSlot))
        } returns Unit

        // Fire toggle; the captured id should be originalId (=100).
        var capturedCallbackId: Long? = null
        vm.toggleTrashed { completedId -> capturedCallbackId = completedId }
        advanceUntilIdle()

        // Simulate the user double-tapping "next" BEFORE the toggle-use-case completes: load
        // a different video so state.videoItem.id is now nextId (=200).
        coEvery { videoRepository.getById(nextId) } returns videoEntity(nextId)
        coEvery { playbackRepository.getByVideoId(nextId) } returns playbackRecord(nextId, false)
        vm.loadVideo(nextId)
        advanceUntilIdle()
        assertEquals(nextId, vm.uiState.value.videoItem?.id)

        // Now the toggle-use-case completes and fires its onSuccess lambda. The lambda was
        // constructed at toggle time and captured videoId=100, so onSuccess(100) must run —
        // NOT onSuccess(200) (which would let a stale Snackbar undo a toggle on the new video).
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, true)
        onSuccessSlot.captured.invoke()
        advanceUntilIdle()

        assertEquals(
            "callback must pass the originally-captured videoId, not the current state's id",
            originalId,
            capturedCallbackId,
        )
    }

    @Test
    fun `playback-record refresh does not overwrite the new video when user switched before completion`() = runTest {
        val vm = createVm()
        val originalId = 100L
        val nextId = 200L

        // Load originalId; its record says isTrashed=false.
        coEvery { videoRepository.getById(originalId) } returns videoEntity(originalId)
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, false)
        vm.loadVideo(originalId)
        advanceUntilIdle()

        val onSuccessSlot = slot<() -> Unit>()
        every {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(onSuccessSlot))
        } returns Unit

        vm.toggleTrashed { /* no-op */ }
        advanceUntilIdle()

        // Switch to nextId BEFORE the toggle-use-case fires onSuccess.
        coEvery { videoRepository.getById(nextId) } returns videoEntity(nextId)
        coEvery { playbackRepository.getByVideoId(nextId) } returns playbackRecord(nextId, false)
        vm.loadVideo(nextId)
        advanceUntilIdle()
        val nextRecord = vm.uiState.value.playbackRecord
        assertEquals(nextId, nextRecord?.videoItemId)

        // Fire the toggle's onSuccess now. The refresh coroutine will query originalId's record
        // (which is now isTrashed=true post-toggle), but MUST NOT overwrite nextId's record.
        coEvery { playbackRepository.getByVideoId(originalId) } returns playbackRecord(originalId, true)
        onSuccessSlot.captured.invoke()
        advanceUntilIdle()

        val finalRecord = vm.uiState.value.playbackRecord
        assertEquals(
            "playback record must still be nextId's (refresh must not clobber the new video)",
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
    fun `duplicate requests before completion invoke the toggle only once`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(100L) } returns videoEntity(100L)
        coEvery { playbackRepository.getByVideoId(100L) } returns playbackRecord(100L, false)
        vm.loadVideo(100L)
        advanceUntilIdle()
        assertTrue(vm.toggleTrashed())
        assertFalse(vm.toggleTrashed())
        advanceUntilIdle()
        verify(exactly = 1) { playbackUndo.performTrashToggleNoGuard(100L, any(), any(), any()) }
    }

    @Test
    fun `successful undo refreshes the current video record`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(100L) } returns videoEntity(100L)
        coEvery { playbackRepository.getByVideoId(100L) } returns playbackRecord(100L, true)
        coEvery { playbackUndo.undo(100L) } returns UndoResult.Success
        vm.loadVideo(100L)
        advanceUntilIdle()
        coEvery { playbackRepository.getByVideoId(100L) } returns playbackRecord(100L, false)

        assertEquals(UndoResult.Success, vm.undoDelete(100L))
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `undo refresh wins over an older delayed toggle refresh`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(100L) } returns videoEntity(100L)
        coEvery { playbackRepository.getByVideoId(100L) } returns playbackRecord(100L, false)
        vm.loadVideo(100L)
        advanceUntilIdle()
        val callback = slot<() -> Unit>()
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(callback)) } returns Unit
        vm.toggleTrashed()
        advanceUntilIdle()
        val oldReadStarted = CompletableDeferred<Unit>()
        val oldRead = CompletableDeferred<PlaybackRecordEntity>()
        var reads = 0
        coEvery { playbackRepository.getByVideoId(100L) } coAnswers {
            if (reads++ == 0) {
                oldReadStarted.complete(Unit)
                oldRead.await()
            } else playbackRecord(100L, false)
        }
        callback.captured()
        runCurrent()
        oldReadStarted.await()
        coEvery { playbackUndo.undo(100L) } returns UndoResult.Success
        assertEquals(UndoResult.Success, vm.undoDelete(100L))
        oldRead.complete(playbackRecord(100L, true))
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `old refresh cannot overwrite reloaded same video`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(any()) } coAnswers { videoEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } coAnswers { playbackRecord(firstArg(), false) }
        vm.loadVideo(100L)
        advanceUntilIdle()
        val callback = slot<() -> Unit>()
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(callback)) } returns Unit
        vm.toggleTrashed()
        advanceUntilIdle()
        val oldRead = CompletableDeferred<PlaybackRecordEntity>()
        var reads = 0
        coEvery { playbackRepository.getByVideoId(100L) } coAnswers {
            if (reads++ == 0) oldRead.await() else playbackRecord(100L, false)
        }
        callback.captured()
        runCurrent()
        vm.loadVideo(200L)
        advanceUntilIdle()
        vm.loadVideo(100L)
        advanceUntilIdle()
        oldRead.complete(playbackRecord(100L, true))
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `undo of previous video does not change current video record`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(any()) } coAnswers { videoEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } coAnswers { playbackRecord(firstArg(), false) }
        coEvery { playbackUndo.undo(100L) } returns UndoResult.Success
        vm.loadVideo(200L)
        advanceUntilIdle()
        vm.undoDelete(100L)
        assertEquals(200L, vm.uiState.value.playbackRecord?.videoItemId)
    }

    @Test
    fun `delayed undo cannot refresh a reloaded video`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(any()) } coAnswers { videoEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } coAnswers { playbackRecord(firstArg(), false) }
        val pending = CompletableDeferred<UndoResult>()
        coEvery { playbackUndo.undo(null) } coAnswers { pending.await() }
        vm.loadVideo(100L)
        runCurrent()
        val undo = async { vm.undoDelete() }
        runCurrent()
        vm.loadVideo(200L)
        runCurrent()
        vm.loadVideo(100L)
        runCurrent()
        pending.complete(UndoResult.Success)
        undo.await()
        coVerify(exactly = 2) { playbackRepository.getByVideoId(100L) }
        assertEquals(false, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `old video callback cannot invalidate current video refresh`() = runTest {
        val vm = createVm()
        coEvery { videoRepository.getById(any()) } coAnswers { videoEntity(firstArg()) }
        coEvery { playbackRepository.getByVideoId(any()) } coAnswers { playbackRecord(firstArg(), false) }
        val callbacks = mutableListOf<() -> Unit>()
        every { playbackUndo.performTrashToggleNoGuard(any(), any(), any(), capture(callbacks)) } returns Unit
        vm.loadVideo(100L)
        runCurrent()
        vm.toggleTrashed()
        runCurrent()
        vm.loadVideo(200L)
        runCurrent()
        vm.toggleTrashed()
        runCurrent()
        val read = CompletableDeferred<PlaybackRecordEntity>()
        coEvery { playbackRepository.getByVideoId(200L) } coAnswers { read.await() }
        callbacks[1]()
        runCurrent()
        callbacks[0]()
        runCurrent()
        read.complete(playbackRecord(200L, true))
        runCurrent()
        assertEquals(true, vm.uiState.value.playbackRecord?.isTrashed)
    }

    @Test
    fun `toggleTrashed is a no-op when no video is loaded`() = runTest {
        val vm = createVm()
        // No loadVideo call → state.videoItem is null → toggle must early-return without
        // touching the use case. The callback is also never invoked.
        var capturedCallbackId: Long? = null

        vm.toggleTrashed { capturedCallbackId = it }
        advanceUntilIdle()

        assertNull(capturedCallbackId)
        // Verify performTrashToggleNoGuard was never called.
        coVerify(exactly = 0) {
            playbackUndo.performTrashToggleNoGuard(any(), any(), any(), any())
        }
    }
}

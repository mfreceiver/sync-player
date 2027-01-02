package cn.vectory.syncplayer.player

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.OrientationPreference
import cn.vectory.syncplayer.playback.actions.UndoResult
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the wiring of [PlayerScreen] — which ViewModel / ExoPlayer calls the screen makes, in
 * which order, and how its own state evolves — behind the [createPlayer] seam. Every case
 * asserts on calls and state only: no structure, no user-facing text, so the screen body can
 * be reorganised freely as long as the behaviour is kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerScreenWiringTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var exoPlayer: ExoPlayer
    private lateinit var viewModel: PlayerViewModel
    private val addedListeners = mutableListOf<Player.Listener>()
    private val uiState = MutableStateFlow(PlayerUiState())
    private val gestureSeekState = MutableStateFlow(GestureSeekUiState())
    private val overlayState = MutableStateFlow(PlayerOverlayUiState())
    private val orientationPreference = MutableStateFlow<OrientationPreference?>(null)
    private val progressScrubState = MutableStateFlow(ProgressScrubUiState())
    private val seekPresentation = MutableStateFlow(SeekPresentation())
    private val currentPosition = MutableStateFlow(0L)
    private var playerPosition = 0L
    private var preparedItem: MediaItem? = null
    private var exits = 0

    @Before
    fun setUp() {
        composeRule.activity.getSharedPreferences("player_guide", 0).edit().putBoolean("read", true).commit()
        exoPlayer = mockk(relaxed = true)
        viewModel = mockk(relaxed = true)
        addedListeners.clear()
        every { exoPlayer.currentPosition } returns POSITION_MS
        every { exoPlayer.duration } returns DURATION_MS
        every { exoPlayer.isPlaying } returns false
        every { exoPlayer.playWhenReady } returns false
        every { exoPlayer.currentMediaItem } answers { preparedItem }
        every { exoPlayer.setMediaItem(any<MediaItem>()) } answers { preparedItem = firstArg() }
        every { exoPlayer.playbackState } returns Player.STATE_ENDED
        every { exoPlayer.applicationLooper } returns Looper.getMainLooper()
        every { exoPlayer.addListener(capture(addedListeners)) } just runs
        every { viewModel.allVideoIds } returns MutableStateFlow(listOf(7L, 8L))
        every { viewModel.uiState } returns uiState
        every { viewModel.gestureSeekState } returns gestureSeekState
        every { viewModel.overlayState } returns overlayState
        every { viewModel.orientationPreference } returns orientationPreference
        every { viewModel.progressScrubState } returns progressScrubState
        every { viewModel.seekPresentation } returns seekPresentation
        every { viewModel.currentPosition } returns currentPosition
        every { viewModel.pendingSeekCommit } returns null
        every { viewModel.consumeRestorePosition(any()) } returns 0L
        composeRule.setContent {
            PlayerScreen(
                viewModel = viewModel,
                videoItemId = VIDEO_ID,
                onExit = { exits++ },
                createPlayer = { exoPlayer },
            )
        }
    }

    @Test
    fun `queue ends disable unavailable buttons without moving play`() {
        showVideo(7L)
        composeRule.onNodeWithTag("player_aurora_previous_video").assertIsNotEnabled()
        val play = composeRule.onNodeWithTag("player_aurora_play")
        val center = play.fetchSemanticsNode().boundsInRoot.center.x
        showVideo(8L)
        composeRule.onNodeWithTag("player_aurora_next_video").assertIsNotEnabled()
        assertEquals(center, play.fetchSemanticsNode().boundsInRoot.center.x, 1f)
    }

    @Test
    fun `top right recycle action tracks trashed state hides with controls and avoids duplicate taps`() {
        showVideo(7L)
        val recycle = composeRule.onNodeWithTag("player_aurora_recycle_action")
        val titleIsland = composeRule.onNodeWithTag("player_top_island").fetchSemanticsNode().boundsInRoot
        val recycleBounds = recycle.fetchSemanticsNode().boundsInRoot
        assertTrue("recycle button must sit right of title island", recycleBounds.left >= titleIsland.right - 0.5f)
        val untrashedDesc = recycle.fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        assertEquals(listOf(composeRule.activity.getString(R.string.player_a11y_recycle_action)), untrashedDesc)

        uiState.value = uiState.value.copy(playbackRecord = PlaybackRecordEntity(videoItemId = 7L, isTrashed = true))
        composeRule.waitForIdle()
        val trashedDesc = recycle.fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        assertEquals(listOf(composeRule.activity.getString(R.string.player_a11y_restore_action)), trashedDesc)

        every { viewModel.toggleTrashed(any()) } returns false
        recycle.performClick()
        verify(exactly = 1) { viewModel.toggleTrashed(any()) }
        recycle.assertIsEnabled()

        var pendingCallback: ((Long) -> Unit)? = null
        every { viewModel.toggleTrashed(any()) } answers {
            pendingCallback = firstArg()
            true
        }
        recycle.performClick()
        recycle.assertIsNotEnabled()
        composeRule.runOnIdle { pendingCallback?.invoke(7L) }
        recycle.assertIsEnabled()

        uiState.value = uiState.value.copy(showControls = false)
        composeRule.waitForIdle()
        recycle.assertDoesNotExist()
    }

    @Test
    fun `bottom controls keep five transport buttons and float speed and rotate on right edge`() {
        showVideo(7L)
        composeRule.onNodeWithTag("player_aurora_open_settings").assertDoesNotExist()
        val prev = composeRule.onNodeWithTag("player_aurora_previous_video").fetchSemanticsNode().boundsInRoot
        val play = composeRule.onNodeWithTag("player_aurora_play").fetchSemanticsNode().boundsInRoot
        val next = composeRule.onNodeWithTag("player_aurora_next_video").fetchSemanticsNode().boundsInRoot
        val rotate = composeRule.onNodeWithTag("player_aurora_rotate").fetchSemanticsNode().boundsInRoot
        val speed = composeRule.onNodeWithTag("player_speed_shortcut").fetchSemanticsNode().boundsInRoot
        val track = composeRule.onNodeWithTag("player_aurora_progress_track").fetchSemanticsNode().boundsInRoot
        val elapsed = composeRule.onNodeWithTag("player_elapsed_time").fetchSemanticsNode().boundsInRoot
        val total = composeRule.onNodeWithTag("player_total_duration").fetchSemanticsNode().boundsInRoot
        assertTrue("previous should sit left of play", prev.center.x < play.center.x)
        assertTrue("play should sit left of next", play.center.x < next.center.x)
        assertTrue("speed should float right of center play button", speed.center.x > play.center.x)
        assertTrue("rotate should float right of center play button", rotate.center.x > play.center.x)
        assertEquals(speed.center.x, rotate.center.x, 1f)
        assertTrue("speed should sit above rotate", speed.center.y < rotate.center.y)
        assertTrue("floating actions should sit above progress bar", rotate.bottom <= track.top + 1f)
        assertTrue("elapsed time should sit left of the progress track", elapsed.right <= track.left + 1f)
        assertTrue("total duration should sit right of the progress track", total.left >= track.right - 1f)
        assertEquals(track.center.y, elapsed.center.y, 1.5f)
        assertEquals(track.center.y, total.center.y, 1.5f)

        uiState.value = uiState.value.copy(showControls = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player_speed_shortcut").assertDoesNotExist()
        composeRule.onNodeWithTag("player_aurora_rotate").assertDoesNotExist()
    }

    @Test
    fun `elapsed and total times stay on opposite ends of the track as speed and controls change`() {
        showVideo(7L)
        fun assertFlankingTrack() {
            val zone = composeRule.onNodeWithTag("player_aurora_progress_zone").fetchSemanticsNode().boundsInRoot
            val elapsed = composeRule.onNodeWithTag("player_elapsed_time").fetchSemanticsNode().boundsInRoot
            val total = composeRule.onNodeWithTag("player_total_duration").fetchSemanticsNode().boundsInRoot
            assertTrue(elapsed.right <= zone.left + 1f)
            assertTrue(total.left >= zone.right - 1f)
            assertEquals(zone.center.y, elapsed.center.y, 1.5f)
            assertEquals(zone.center.y, total.center.y, 1.5f)
            if (uiState.value.showControls) {
                val speed = composeRule.onNodeWithTag("player_speed_shortcut").fetchSemanticsNode().boundsInRoot
                assertFalse(elapsed.overlaps(speed))
                assertFalse(total.overlaps(speed))
            }
        }
        assertFlankingTrack()
        uiState.value = uiState.value.copy(playbackSpeed = 1.5f, duration = 36_000_000L)
        seekPresentation.value = SeekPresentation(phase = SeekPhase.Dragging, targetMs = 18_000_000L)
        assertFlankingTrack()
        gestureSeekState.value = gestureSeekState.value.copy(isSeeking = true)
        uiState.value = uiState.value.copy(showControls = false)
        assertFlankingTrack()
    }

    @Test
    fun `title and playback actions hide and return together in both modes`() {
        showVideo(7L)
        for (fullscreen in listOf(true, false)) {
            uiState.value = uiState.value.copy(isFullscreen = fullscreen, showControls = false)
            composeRule.onNodeWithTag("player_aurora_exit").assertDoesNotExist()
            composeRule.onNodeWithTag("player_aurora_play").assertDoesNotExist()
            uiState.value = uiState.value.copy(showControls = true)
            composeRule.onNodeWithTag("player_aurora_exit").assertExists()
            composeRule.onNodeWithTag("player_aurora_play").assertExists()
        }
    }

    @Test
    fun `dragging keeps time in the progress row without a preview or height jump`() {
        showVideo(7L)
        val idleProgress = composeRule.onNodeWithTag("player_aurora_progress_zone").fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag("player_elapsed_time").assertExists()
        composeRule.onNodeWithTag("player_total_duration").assertExists()
        seekPresentation.value = SeekPresentation(
            phase = SeekPhase.Dragging, input = SeekInput.Track, targetMs = 20_000L
        )
        uiState.value = uiState.value.copy(isUserSeeking = true)
        val draggingProgress = composeRule
            .onNodeWithTag("player_aurora_progress_zone")
            .fetchSemanticsNode()
            .boundsInRoot
        assertEquals(idleProgress.top, draggingProgress.top, 0.5f)
        assertEquals(idleProgress.bottom, draggingProgress.bottom, 0.5f)
        composeRule.onNodeWithTag("player_seek_delta").assertDoesNotExist()
        composeRule.onNodeWithTag("player_elapsed_time").assertExists()
        composeRule.onNodeWithTag("player_total_duration").assertExists()
        composeRule.onNodeWithTag("player_aurora_coarse_preview").assertDoesNotExist()
        composeRule.onNodeWithTag("player_aurora_progress_zone").assertExists()
    }

    @Test
    fun `gesture seeking with hidden controls does not show speed shortcut`() {
        showVideo(7L)
        uiState.value = uiState.value.copy(showControls = false)
        gestureSeekState.value = gestureSeekState.value.copy(isSeeking = true)
        composeRule.onNodeWithTag("player_aurora_progress_zone").assertExists()
        composeRule.onNodeWithTag("player_speed_shortcut").assertDoesNotExist()
        composeRule.onNodeWithTag("player_aurora_exit").assertDoesNotExist()
        composeRule.onNodeWithTag("player_aurora_coarse_preview").assertDoesNotExist()
    }

    @Test
    fun `speed shortcut applies selection and closes menu`() {
        showVideo(7L)
        composeRule.onNodeWithTag("player_speed_shortcut").performClick()
        composeRule.onNodeWithTag("player_speed_option_1.5").performClick()
        verify(exactly = 1) { viewModel.setPlaybackSpeed(1.5f) }
        composeRule.onNodeWithTag("player_speed_option_1.5").assertDoesNotExist()
    }

    @Test
    fun `ON_STOP pauses clears the autoplay intent and saves progress for the current media`() {
        showVideo(7L)
        verify(exactly = 1) { exoPlayer.play() }

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)

        verify(exactly = 1) { exoPlayer.pause() }
        verify(exactly = 1) { viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L) }

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        showVideo(8L)

        verify(exactly = 2) { exoPlayer.prepare() }
        // Only item 7 autoplayed: the stop cleared the intent before item 8 was prepared.
        verify(exactly = 1) { exoPlayer.play() }
    }

    @Test
    fun `failed switch on reentry never saves an unbound engine on stop or disposal`() {
        uiState.value = uiState.value.copy(
            videoItem = VideoItemEntity(id = 7L, relativePath = "dir/7.mp4", fileName = "7.mp4", fileSize = 1L),
            loadFailure = 8L,
        )
        composeRule.waitForIdle()
        verify(exactly = 0) { exoPlayer.prepare() }

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        verify(exactly = 1) { exoPlayer.pause() }
        verify(exactly = 0) { viewModel.saveProgress(any(), any(), any()) }

        composeRule.activityRule.scenario.close()
        verify(exactly = 0) { viewModel.saveProgress(any(), any(), any()) }
        verify(exactly = 1) { exoPlayer.release() }
    }

    @Test
    fun `EOF advances with autoplay forced on and records the auto switch time`() {
        val listener = screenListener()
        showVideo(7L)
        every { viewModel.getNextVideoId() } returns 8L
        // A system pause clears the intent first, so item 8 can only start because EOF forced it back on.
        listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)

        verifyOrder {
            viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L)
            exoPlayer.pause()
            viewModel.loadVideo(8L)
        }
        verify(exactly = 1) { viewModel.updateAutoSwitchTime() }
        verify(exactly = 1) { exoPlayer.pause() }

        showVideo(8L)

        // Item 7 via the initial intent, item 8 via EOF after that intent had been cleared.
        verify(exactly = 2) { exoPlayer.play() }
    }

    @Test
    fun `EOF without a next item exits exactly once even if the callback repeats`() {
        val listener = screenListener()
        showVideo(7L)
        every { viewModel.getNextVideoId() } returns null

        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        uiState.value = uiState.value.copy(queueExhausted = true)
        composeRule.waitForIdle()

        assertEquals(1, exits)
    }

    @Test
    fun `system pause is adopted into the autoplay intent while a user request is ignored`() {
        val listener = screenListener()
        showVideo(7L)

        listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        showVideo(8L)
        listener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        showVideo(9L)

        verify(exactly = 3) { exoPlayer.prepare() }
        // Only item 7 (initial intent): the focus loss was adopted, the user request was not.
        verify(exactly = 1) { exoPlayer.play() }
    }

    @Test
    fun `manual switch saves outgoing progress then pauses then loads the target`() {
        showVideo(7L)
        every { viewModel.getNextVideoId() } returns 8L

        composeRule.onNodeWithTag("player_aurora_next_video").performClick()

        verifyOrder {
            viewModel.showOverlay(PlayerOverlay.Next)
            viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L)
            exoPlayer.pause()
            viewModel.loadVideo(8L)
        }
        verify(exactly = 0) { viewModel.updateAutoSwitchTime() }

        // The button path is not debounced — only the gesture NEXT zone has the 500 ms guard.
        composeRule.onNodeWithTag("player_aurora_next_video").performClick()
        verify(exactly = 2) { viewModel.loadVideo(8L) }
    }

    @Test
    fun `manual switch reads the play state before pausing`() {
        val listener = screenListener()
        showVideo(7L)
        every { viewModel.getNextVideoId() } returns 8L
        var playWhenReady = false
        every { exoPlayer.playWhenReady } answers { playWhenReady }
        every { exoPlayer.pause() } answers { playWhenReady = false }
        // The intent is cleared, but the user is playing: the switch must carry "playing" over.
        listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        playWhenReady = true

        composeRule.onNodeWithTag("player_aurora_next_video").performClick()
        showVideo(8L)

        // Item 7 via the initial intent; item 8 because the switch read "playing" before pausing.
        verify(exactly = 2) { exoPlayer.play() }
    }

    @Test
    fun `disposing saves progress before releasing and removes the listener exactly once`() {
        val listener = screenListener()
        showVideo(7L)
        uiState.value = uiState.value.copy(playbackSpeed = 1.5f)
        uiState.value = uiState.value.copy(currentGainDb = 3f)
        uiState.value = uiState.value.copy(duration = 100L)
        composeRule.waitForIdle()
        verify(exactly = 1) { exoPlayer.addListener(listener) }

        composeRule.activityRule.scenario.close()

        verifyOrder {
            viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L)
            exoPlayer.release()
        }
        // Once from the ON_STOP observer while the activity is being destroyed, once from disposal.
        verify(exactly = 2) { viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L) }
        verify(exactly = 1) { exoPlayer.removeListener(listener) }
        verify(exactly = 1) { exoPlayer.release() }
    }

    @Test
    fun `back press exits once and leaves the progress save to disposal`() {
        showVideo(7L)

        pressBack()
        pressBack()

        assertEquals(1, exits)
        verify(exactly = 0) { viewModel.saveProgress(any(), any(), any()) }
        verify(exactly = 1) { exoPlayer.pause() }

        composeRule.activityRule.scenario.close()

        // ON_STOP observer + disposal; doExit itself never saved (asserted above).
        verify(exactly = 2) { viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L) }
    }

    @Test
    fun `error event is cleared after its snackbar and a new sequence is shown again`() {
        uiState.value = uiState.value.copy(error = ErrorEvent("first", seq = 1L))
        composeRule.waitForIdle()
        advancePastSnackbarDuration()

        verify(exactly = 1) { viewModel.clearError(1L) }

        uiState.value = uiState.value.copy(error = ErrorEvent("second", seq = 2L))
        composeRule.waitForIdle()
        advancePastSnackbarDuration()

        verify(exactly = 1) { viewModel.clearError(2L) }
    }

    @Test
    fun `undo action targets the video captured at toggle time`() {
        showVideo(7L)
        every { viewModel.toggleTrashed(any()) } answers { firstArg<(Long) -> Unit>().invoke(7L); true }
        coEvery { viewModel.undoDelete(any()) } returns UndoResult.Success
        // The undo confirmation only stays up for a fixed window and automatic idling would
        // run straight through it before the action can be clicked: drive the clock by hand.
        composeRule.mainClock.autoAdvance = false

        composeRule.runOnIdle {
            gestureView().gestureListener?.onDoubleTap(GesturePlayerView.DoubleTapZone.CENTER_BOTTOM, 0.5f, 0.8f)
        }
        val undoLabel = composeRule.activity.getString(R.string.undo_action)
        advanceUntil { composeRule.onAllNodesWithText(undoLabel).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(undoLabel).performClick()
        composeRule.mainClock.advanceTimeBy(FRAME_SETTLE_MS)

        coVerify(exactly = 1) { viewModel.undoDelete(expectedId = 7L) }
    }

    @Test
    fun `progress poll keeps writing progress while the player plays and stops once it does not`() {
        showVideo(7L)
        var playing = true
        var progressWrites = 0
        every { exoPlayer.isPlaying } answers { playing }
        every { viewModel.updatePlaybackProgress(any(), any(), any()) } answers { progressWrites++ }
        composeRule.mainClock.autoAdvance = false

        // The composition key says "playing"; only the live player can end the poll (AND-063).
        uiState.value = uiState.value.copy(isPlaying = true)
        composeRule.mainClock.advanceTimeBy(POLL_WINDOW_MS)
        val writesWhilePlaying = progressWrites

        playing = false
        composeRule.mainClock.advanceTimeBy(POLL_WINDOW_MS)

        assertTrue(writesWhilePlaying > 0)
        assertEquals(writesWhilePlaying, progressWrites)
    }

    @Test
    fun `progress poll stops rewriting the gesture position once a gesture seek starts`() {
        val gestureView = startGestureSeekMidPoll()

        // GesturePlayerView offsets its seek target from currentPosition: the base has to stay
        // where playback was when the gesture began, not follow the player underneath it.
        assertEquals(1_000L, gestureView.currentPosition)
        // Only the gesture view write is held back; the poll itself keeps feeding progress.
        verify { viewModel.updatePlaybackProgress(5_000L, DURATION_MS, videoId = VIDEO_ID) }
    }

    @Test
    fun `progress poll resumes rewriting the gesture position once the gesture seek ends`() {
        val gestureView = startGestureSeekMidPoll()
        assertEquals(1_000L, gestureView.currentPosition)

        playerPosition = 9_000L
        gestureSeekState.value = gestureSeekState.value.copy(isSeeking = false)
        composeRule.mainClock.advanceTimeBy(POLL_WINDOW_MS)

        assertEquals(9_000L, gestureView.currentPosition)
    }

    /**
     * Drives the poll by hand from 1 s, then starts a gesture seek while the player has already
     * moved on to 5 s. Playback itself does not change, so only the live gesture flag can tell
     * the running poll to hold the position base. Returns the screen's [GesturePlayerView].
     */
    private fun startGestureSeekMidPoll(): GesturePlayerView {
        showVideo(7L)
        playerPosition = 1_000L
        var pollTicks = 0
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.currentPosition } answers { playerPosition }
        every { viewModel.updatePlaybackProgress(any(), any(), any()) } answers { pollTicks++ }
        composeRule.mainClock.autoAdvance = false

        uiState.value = uiState.value.copy(isPlaying = true)
        composeRule.mainClock.advanceTimeBy(POLL_WINDOW_MS)
        val gestureView = gestureView()
        assertEquals(1_000L, gestureView.currentPosition)

        gestureSeekState.value = gestureSeekState.value.copy(isSeeking = true)
        // A tick that falls due in the frame of the change still runs before that frame's
        // recomposition, so let two more ticks pass — the player still at 1 s — before playback
        // moves on. From then on only the live flag can hold the position base.
        val ticksAtGestureStart = pollTicks
        advanceUntil { pollTicks >= ticksAtGestureStart + 2 }

        playerPosition = 5_000L
        composeRule.mainClock.advanceTimeBy(POLL_WINDOW_MS)
        return gestureView
    }

    /**
     * The screen builds its [GesturePlayerView] itself; it is looked up in the view tree only to
     * read the position base the poll writes.
     */
    private fun gestureView(): GesturePlayerView {
        fun find(view: View): GesturePlayerView? {
            if (view is GesturePlayerView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return requireNotNull(find(composeRule.activity.findViewById(android.R.id.content))) {
            "GesturePlayerView is not in the view tree"
        }
    }

    /**
     * The listener PlayerScreen registers on the player. PlayerView registers its own listener
     * too, so ours is identified by behaviour: only it forwards is-playing to the ViewModel.
     */
    private fun screenListener(): Player.Listener {
        clearMocks(viewModel, recordedCalls = true, answers = false)
        return addedListeners.first { listener ->
            listener.onIsPlayingChanged(true)
            runCatching { verify(exactly = 1) { viewModel.setPlaying(true) } }.isSuccess
        }
    }

    private fun showVideo(id: Long) {
        uiState.value = uiState.value.copy(
            videoItem = VideoItemEntity(
                id = id,
                relativePath = "dir/$id.mp4",
                fileName = "$id.mp4",
                fileSize = 1L,
            ),
        )
        composeRule.waitForIdle()
    }

    private fun pressBack() {
        composeRule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    }

    private fun advancePastSnackbarDuration() {
        composeRule.mainClock.advanceTimeBy(SNACKBAR_WINDOW_MS)
        composeRule.waitForIdle()
    }

    /** Advances the hand-driven clock in small steps until [condition] holds (autoAdvance off). */
    private fun advanceUntil(timeoutMs: Long = STEP_LIMIT_MS, condition: () -> Boolean) {
        var elapsed = 0L
        while (!condition() && elapsed < timeoutMs) {
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            elapsed += STEP_MS
        }
        assertTrue("condition not met within ${timeoutMs}ms of virtual time", condition())
    }

    private companion object {
        const val VIDEO_ID = 7L
        const val POSITION_MS = 12_000L
        const val DURATION_MS = 120_000L
        const val SNACKBAR_WINDOW_MS = 10_000L
        const val FRAME_SETTLE_MS = 300L
        const val POLL_WINDOW_MS = 1_000L
        const val STEP_MS = 100L
        const val STEP_LIMIT_MS = 900L
    }
}

package cn.vectory.syncplayer.player

import android.app.Activity
import android.media.AudioManager
import android.view.Window
import androidx.compose.runtime.mutableIntStateOf
import androidx.media3.common.PlaybackParameters
import androidx.compose.runtime.mutableStateOf
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.player.GesturePlayerView.DoubleTapZone
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the pure gesture listener built by [createGestureListener]: one case per callback family,
 * asserting on ViewModel calls, engine state and holder writes only — never on text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerGestureListenerTest {

    private lateinit var exoPlayer: ExoPlayer
    private lateinit var viewModel: PlayerViewModel
    private lateinit var window: Window
    private lateinit var audioManager: AudioManager
    private val uiState = mutableStateOf(PlayerUiState())
    private val rippleEvent = mutableStateOf<RippleEvent?>(null)
    private val pendingUndoId = mutableStateOf<Long?>(null)
    private val pendingUndoTrigger = mutableIntStateOf(0)

    private val switched = mutableListOf<Pair<Long, PlayerOverlay>>()
    private var toggles = 0
    private var exits = 0

    private lateinit var listener: GesturePlayerView.GestureListener

    @Before
    fun setUp() {
        exoPlayer = mockk(relaxed = true)
        viewModel = mockk(relaxed = true)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        window = activity.window
        audioManager = activity.getSystemService(Activity.AUDIO_SERVICE) as AudioManager
        every { exoPlayer.duration } returns DURATION_MS
        listener = createGestureListener(
            deps = GestureBindingDeps(
                context = activity,
                window = window,
                exoPlayer = exoPlayer,
                viewModel = viewModel,
                uiState = uiState,
                rippleEvent = rippleEvent,
                pendingUndoId = pendingUndoId,
                pendingUndoTrigger = pendingUndoTrigger,
            ),
            actions = PlayerActions(
                togglePlay = { toggles++ },
                switchToVideo = { id, overlay -> switched += id to overlay },
                doExit = { exits++ },
            ),
        )
    }

    @Test
    fun `double tap next switches with the Next overlay and bumps the ripple sequence`() {
        every { viewModel.getNextVideoId() } returns 8L
        listener.onDoubleTap(DoubleTapZone.NEXT, 0.9f, 0.5f)
        assertEquals(listOf(8L to PlayerOverlay.Next), switched)
        assertEquals(RippleEvent(1L, 0.9f, 0.5f), rippleEvent.value)
        verify(exactly = 0) { viewModel.getPrevVideoId() }
    }

    @Test
    fun `double tap next within the guard window is ignored`() {
        uiState.value = PlayerUiState(lastAutoSwitchTime = System.currentTimeMillis())
        listener.onDoubleTap(DoubleTapZone.NEXT, 0.9f, 0.5f)
        assertEquals(emptyList<Pair<Long, PlayerOverlay>>(), switched)
        verify(exactly = 0) { viewModel.getNextVideoId() }
    }

    @Test
    fun `double tap next outside the guard window switches`() {
        uiState.value = PlayerUiState(lastAutoSwitchTime = System.currentTimeMillis() - 60_000L)
        every { viewModel.getNextVideoId() } returns 8L
        listener.onDoubleTap(DoubleTapZone.NEXT, 0.9f, 0.5f)
        assertEquals(listOf(8L to PlayerOverlay.Next), switched)
    }

    @Test
    fun `double tap next without a next item shows NoNext and does not switch`() {
        every { viewModel.getNextVideoId() } returns null
        listener.onDoubleTap(DoubleTapZone.NEXT, 0.9f, 0.5f)
        assertEquals(emptyList<Pair<Long, PlayerOverlay>>(), switched)
        verify { viewModel.showOverlay(PlayerOverlay.NoNext) }
    }

    @Test
    fun `double tap previous switches with the Previous overlay`() {
        every { viewModel.getPrevVideoId() } returns 3L
        listener.onDoubleTap(DoubleTapZone.PREVIOUS, 0.1f, 0.5f)
        assertEquals(listOf(3L to PlayerOverlay.Previous), switched)
        verify(exactly = 0) { viewModel.getNextVideoId() }
    }

    @Test
    fun `double tap previous without a previous item shows NoPrevious`() {
        every { viewModel.getPrevVideoId() } returns null
        listener.onDoubleTap(DoubleTapZone.PREVIOUS, 0.1f, 0.5f)
        assertEquals(emptyList<Pair<Long, PlayerOverlay>>(), switched)
        verify { viewModel.showOverlay(PlayerOverlay.NoPrevious) }
    }

    @Test
    fun `double tap centre toggles play`() {
        listener.onDoubleTap(DoubleTapZone.CENTER_TOP, 0.5f, 0.2f)
        assertEquals(1, toggles)
        assertEquals(0, switched.size)
    }

    @Test
    fun `double tap lower centre with quick recycle on trashes and triggers undo with the captured id`() {
        uiState.value = PlayerUiState(quickRecycle = true)
        every { viewModel.toggleTrashed(any()) } answers {
            firstArg<(Long) -> Unit>().invoke(7L)
            true
        }
        listener.onDoubleTap(DoubleTapZone.CENTER_BOTTOM, 0.5f, 0.8f)
        verifyOrder {
            viewModel.toggleTrashed(any())
            viewModel.showOverlay(PlayerOverlay.TrashAction(isIn = true))
        }
        assertEquals(7L, pendingUndoId.value)
        assertEquals(1, pendingUndoTrigger.intValue)
        assertEquals(0, toggles)
    }

    @Test
    fun `quick recycle reports success only after completion`() {
        uiState.value = PlayerUiState(quickRecycle = true)
        val callback = io.mockk.slot<(Long) -> Unit>()
        every { viewModel.toggleTrashed(capture(callback)) } returns true
        listener.onDoubleTap(DoubleTapZone.CENTER_BOTTOM, 0.5f, 0.8f)
        verify(exactly = 0) { viewModel.showOverlay(any<PlayerOverlay.TrashAction>()) }
        assertEquals(0, pendingUndoTrigger.intValue)
        callback.captured(7L)
        verify(exactly = 1) { viewModel.showOverlay(PlayerOverlay.TrashAction(true)) }
        assertEquals(7L, pendingUndoId.value)
    }

    @Test
    fun `double tap lower centre with quick recycle off toggles play instead`() {
        uiState.value = PlayerUiState(quickRecycle = false)
        listener.onDoubleTap(DoubleTapZone.CENTER_BOTTOM, 0.5f, 0.8f)
        assertEquals(1, toggles)
        verify(exactly = 0) { viewModel.toggleTrashed(any()) }
        assertEquals(0, pendingUndoTrigger.intValue)
    }

    @Test
    fun `seek start overlay and finish commit from the frozen base`() {
        every { viewModel.onGestureSeekStarted(1_000L, DURATION_MS) } returns 5L
        every { viewModel.onGestureSeekFinished(any(), any()) } answers { firstArg<Long>() }
        every { viewModel.pendingSeekCommit } answers {
            SeekCommitRecord(mediaGeneration = 1L, session = 5L, commitId = 1L, targetMs = 4_000L)
        }
        listener.onSeekStarted(1_000L)
        listener.onSeekOverlay(2_500L, DURATION_MS)
        listener.onSeekTo(3_000L, 1_000L)
        verifyOrder {
            viewModel.onGestureSeekStarted(1_000L, DURATION_MS)
            viewModel.onGestureSeekChanged(2_500L, DURATION_MS, 5L)
            viewModel.onGestureSeekFinished(4_000L, 5L)
        }
        verify { exoPlayer.seekTo(4_000L) }
    }

    @Test
    fun `seek target past the end is clamped to the duration`() {
        every { viewModel.onGestureSeekStarted(1_000L, DURATION_MS) } returns 5L
        every { viewModel.onGestureSeekFinished(any(), any()) } returns null
        listener.onSeekStarted(1_000L)
        listener.onSeekTo(50_000L, 1_000L)
        verify { viewModel.onGestureSeekFinished(DURATION_MS, 5L) }
        verify(exactly = 0) { exoPlayer.seekTo(any()) }
    }

    @Test
    fun `a seek the view model does not own commits nothing`() {
        every { viewModel.onGestureSeekStarted(1_000L, DURATION_MS) } returns 5L
        every { viewModel.onGestureSeekFinished(any(), any()) } returns null
        listener.onSeekStarted(1_000L)
        listener.onSeekTo(2_000L, 1_000L)
        verify(exactly = 0) { exoPlayer.seekTo(any()) }
    }

    @Test
    fun `cancelled seek cancels the session and commits nothing`() {
        every { viewModel.onGestureSeekStarted(1_000L, DURATION_MS) } returns 5L
        listener.onSeekStarted(1_000L)
        listener.onSeekCancelled()
        verify { viewModel.onGestureSeekCancelled(5L) }
        verify(exactly = 0) { viewModel.onGestureSeekFinished(any(), any()) }
        verify(exactly = 0) { exoPlayer.seekTo(any()) }
    }

    @Test
    fun `long press sets double speed and releasing restores the configured speed`() {
        uiState.value = PlayerUiState(playbackSpeed = 1.5f)
        val speeds = mutableListOf<Float>()
        every { exoPlayer.playbackParameters = any() } answers {
            speeds += firstArg<PlaybackParameters>().speed
        }
        listener.onLongPressSpeedOverlay(2.0f)
        listener.onSpeedUpChanged(true)
        listener.onSpeedUpChanged(false)
        assertEquals(listOf(2.0f, 1.5f), speeds)
        verifyOrder {
            viewModel.setSpeedOverlay(2.0f)
            viewModel.setLongPressing(true)
            viewModel.setLongPressing(false)
        }
    }

    @Test
    fun `hide overlay and edge back reach the view model and the exit path`() {
        listener.onHideOverlay()
        listener.onEdgeBack()
        verify { viewModel.setSpeedOverlay(null) }
        verify(exactly = 0) { viewModel.hideOverlay() }
        assertEquals(1, exits)
    }

    @Test
    fun `zero maximum volume does not set volume or show overlay`() {
        val context = mockk<android.content.Context>()
        val audio = mockk<AudioManager>()
        every { context.getSystemService(android.content.Context.AUDIO_SERVICE) } returns audio
        every { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } returns 0
        val zeroVolumeListener = createGestureListener(
            GestureBindingDeps(context, window, exoPlayer, viewModel, uiState, rippleEvent, pendingUndoId,
                pendingUndoTrigger),
            PlayerActions({}, { _, _ -> }, {}),
        )
        zeroVolumeListener.onVolumeChanged(1f)
        verify(exactly = 0) { audio.setStreamVolume(any(), any(), any()) }
        verify(exactly = 0) { viewModel.showOverlay(any()) }
    }

    @Test
    fun `volume swipe raises the stream volume and reports the clamped percent`() {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, max / 2, 0)
        listener.onVolumeGestureStart()
        listener.onVolumeChanged(1.0f)
        assertEquals(max, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
        verify { viewModel.showOverlay(PlayerOverlay.Volume(100)) }
    }

    @Test
    fun `volume swipe down lowers the stream volume and clamps at zero`() {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        listener.onVolumeGestureStart()
        listener.onVolumeChanged(-1.0f)
        assertEquals(0, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
        verify { viewModel.showOverlay(PlayerOverlay.Volume(0)) }
    }

    @Test
    fun `brightness swipe sets the window brightness clamped to the unit range`() {
        listener.onBrightnessChanged(0.25f)
        assertEquals(0.75f, window.attributes.screenBrightness, 0.001f)
        verify { viewModel.showOverlay(PlayerOverlay.Brightness(75)) }
    }

    @Test
    fun `brightness swipe is clamped at the top of the range`() {
        listener.onBrightnessChanged(5f)
        assertEquals(1f, window.attributes.screenBrightness, 0.001f)
        verify { viewModel.showOverlay(PlayerOverlay.Brightness(100)) }
    }
}

private const val DURATION_MS = 10_000L

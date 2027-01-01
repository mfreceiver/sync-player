package cn.vectory.syncplayer.player

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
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
 * Pins the engine listener built by [createPlayerListener]: one case per callback, asserting
 * on ViewModel calls, engine calls and session writes only — never on text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerEngineListenerTest {

    private lateinit var exoPlayer: ExoPlayer
    private lateinit var viewModel: PlayerViewModel
    private lateinit var gestureView: GesturePlayerView
    private lateinit var seekCommitListener: SeekCommitListener
    private val currentMediaId = mutableStateOf<Long?>(null)
    private val pendingAutoplay = mutableStateOf(true)
    private val isExiting = mutableStateOf(false)
    private var exits = 0
    private val engineSession = PlayerEngineSession()

    private lateinit var listener: Player.Listener

    @Before
    fun setUp() {
        exoPlayer = mockk(relaxed = true)
        viewModel = mockk(relaxed = true)
        val context = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        gestureView = GesturePlayerView(context)
        seekCommitListener = SeekCommitListener(viewModel)
        every { exoPlayer.currentPosition } returns POSITION_MS
        every { exoPlayer.duration } returns DURATION_MS
        every { exoPlayer.currentMediaItem } returns null
        listener = createPlayerListener(
            deps = PlayerEngineDeps(
                exoPlayer = exoPlayer,
                viewModel = viewModel,
                gestureView = gestureView,
                seekCommitListener = seekCommitListener,
                session = PlayerSessionState(currentMediaId, pendingAutoplay, isExiting, engineSession),
            ),
            callbacks = PlayerEngineCallbacks(onExit = { exits++ }),
        )
    }

    @Test
    fun `EOF forces the autoplay intent on, saves progress, pauses and loads the next item in order`() {
        bind()
        pendingAutoplay.value = false
        every { viewModel.getNextVideoId() } returns 8L
        every { exoPlayer.playWhenReady } returns false

        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)

        // EOF ignores the current play state: the intent is forced back on.
        assertEquals(true, pendingAutoplay.value)
        assertEquals(false, gestureView.interactionEnabled)
        verifyOrder {
            viewModel.updateAutoSwitchTime()
            viewModel.saveProgress(POSITION_MS, DURATION_MS, videoId = 7L)
            exoPlayer.pause()
            viewModel.loadVideo(8L)
        }
        verify(exactly = 1) { exoPlayer.pause() }
        verify(exactly = 1) { viewModel.loadVideo(8L) }
    }

    @Test
    fun `unbound engine callbacks do not attribute progress to retained video`() {
        every { viewModel.uiState } returns MutableStateFlow(PlayerUiState(videoItem = video(7L)))
        every { viewModel.getNextVideoId() } returns 8L

        listener.onPlaybackStateChanged(Player.STATE_IDLE)
        listener.onPositionDiscontinuity(positionInfo(0L), positionInfo(4_000L), Player.DISCONTINUITY_REASON_SEEK)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)

        verify(exactly = 0) { viewModel.updatePlaybackProgress(any(), any(), any()) }
        verify(exactly = 0) { viewModel.saveProgress(any(), any(), any()) }
        verify(exactly = 0) { exoPlayer.pause() }
        verify(exactly = 0) { viewModel.loadVideo(8L) }
    }

    @Test
    fun `EOF without a next item exits exactly once even if the callback repeats`() {
        bind()
        every { viewModel.getNextVideoId() } returns null

        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        listener.onPlaybackStateChanged(Player.STATE_ENDED)

        assertEquals(1, exits)
        assertEquals(true, isExiting.value)
        verify(exactly = 0) { exoPlayer.pause() }
    }

    @Test
    fun `is playing forwards to the view model`() {
        listener.onIsPlayingChanged(true)
        verify(exactly = 1) { viewModel.setPlaying(true) }
        listener.onIsPlayingChanged(false)
        verify(exactly = 1) { viewModel.setPlaying(false) }
    }

    @Test
    fun `seek discontinuity reports the new position and keeps the gesture base in sync`() {
        bind()
        gestureView.currentPosition = 0L

        listener.onPositionDiscontinuity(positionInfo(0L), positionInfo(4_000L), Player.DISCONTINUITY_REASON_SEEK)

        verify(exactly = 1) { viewModel.observeSeekPosition(4_000L) }
        verify(exactly = 0) { viewModel.updatePlaybackProgress(any(), any(), any()) }
        assertEquals(4_000L, gestureView.currentPosition)
    }

    @Test
    fun `the gesture base is written for the current media only`() {
        // The first guarded write (AND-064 comment block in the original) is scoped to the
        // media the screen is showing; a late event for a previous item must not move it.
        currentMediaId.value = 7L
        every { viewModel.uiState } returns MutableStateFlow(PlayerUiState(videoItem = video(8L)))
        gestureView.currentPosition = 0L

        listener.onPositionDiscontinuity(positionInfo(0L), positionInfo(4_000L), Player.DISCONTINUITY_REASON_SEEK)

        assertEquals(0L, gestureView.currentPosition)
    }

    @Test
    fun `discontinuity for another media item is ignored`() {
        // The event carries a URI that differs from the engine's current item: a stale callback
        // for the previous item must not be attributed to the one on screen.
        currentMediaId.value = 7L
        every { viewModel.uiState } returns MutableStateFlow(PlayerUiState(videoItem = video(7L)))
        every { exoPlayer.currentMediaItem } returns MediaItem.fromUri("file:///tmp/current.mp4")
        val foreign = positionInfo("file:///tmp/other.mp4", 9_000L)

        listener.onPositionDiscontinuity(positionInfo(0L), foreign, Player.DISCONTINUITY_REASON_SEEK)

        verify(exactly = 0) { viewModel.updatePlaybackProgress(any(), any(), any()) }
        verify(exactly = 0) { viewModel.observeSeekPosition(any()) }
        assertEquals(0L, gestureView.currentPosition)
    }

    @Test
    fun `discontinuity for the current media item is accepted`() {
        bind()
        val sameItem = positionInfo(MediaUris.mediaUri(7L).toString(), 4_000L)

        listener.onPositionDiscontinuity(positionInfo(0L), sameItem, Player.DISCONTINUITY_REASON_SEEK)

        verify(exactly = 1) { viewModel.observeSeekPosition(4_000L) }
        verify(exactly = 0) { viewModel.updatePlaybackProgress(any(), any(), any()) }
    }

    @Test
    fun `EOF is ignored when current media has a load failure overlay`() {
        bind()
        every { viewModel.uiState } returns MutableStateFlow(
            PlayerUiState(videoItem = video(7L), isLoadingVideo = false, loadFailure = 7L),
        )
        every { exoPlayer.playbackState } returns Player.STATE_ENDED
        every { viewModel.getNextVideoId() } returns 8L

        listener.onPlaybackStateChanged(Player.STATE_ENDED)

        verify(exactly = 0) { viewModel.loadVideo(any()) }
        verify(exactly = 0) { viewModel.saveProgress(any(), any(), any()) }
        assertEquals(0, exits)
    }

    @Test
    fun `the gesture base follows a discontinuity only while no gesture seek is active`() {
        // AND-064: the base is intentionally frozen mid-drag, so the write is gated on
        // isGestureSeeking. The gate itself is driven by the view, which a unit test cannot
        // flip from outside; pin the un-gated side of the branch here.
        bind()
        gestureView.currentPosition = 0L

        listener.onPositionDiscontinuity(positionInfo(0L), positionInfo(4_000L), Player.DISCONTINUITY_REASON_SEEK)

        assertEquals(4_000L, gestureView.currentPosition)
    }

    @Test
    fun `seek discontinuity is forwarded to the seek commit listener`() {
        bind()
        // No pending commit: SeekCommitListener only observes the position.
        listener.onPositionDiscontinuity(positionInfo(0L), positionInfo(4_000L), Player.DISCONTINUITY_REASON_SEEK)
        verify(exactly = 1) { viewModel.observeSeekPosition(4_000L) }

        // A non-seek discontinuity (auto transition) is not routed to the commit listener.
        listener.onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(0L),
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
        )
        verify(exactly = 1) { viewModel.observeSeekPosition(any()) }
    }

    @Test
    fun `player error reports the structured failure and terminates the seek commit with the position`() {
        every { viewModel.pendingSeekCommit } returns
            pendingRecord

        listener.onPlayerError(
            PlaybackException(
                "secret /data/user/0/secret.mp4",
                null,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            ),
        )

        verify(exactly = 1) { viewModel.onPlayerError() }
        verify(exactly = 1) {
            viewModel.terminateSeek(pendingRecord, POSITION_MS)
        }
    }

    @Test
    fun `IDLE terminates the pending seek commit with the player position`() {
        every { viewModel.pendingSeekCommit } returns pendingRecord
        listener.onPlaybackStateChanged(Player.STATE_IDLE)
        verify(exactly = 1) { viewModel.terminateSeek(pendingRecord, POSITION_MS) }
    }

    @Test
    fun `IDLE with no pending seek commit does not terminate anything`() {
        every { viewModel.pendingSeekCommit } returns null
        listener.onPlaybackStateChanged(Player.STATE_IDLE)
        verify(exactly = 0) { viewModel.terminateSeek(any(), any()) }
    }

    private fun bind() {
        currentMediaId.value = 7L
        engineSession.beginPrepare(7L)
        every { viewModel.uiState } returns MutableStateFlow(PlayerUiState(videoItem = video(7L)))
        every { exoPlayer.currentMediaItem } returns MediaItem.fromUri(MediaUris.mediaUri(7L))
        every { exoPlayer.playbackState } returns Player.STATE_ENDED
    }

    private val pendingRecord = SeekCommitRecord(mediaGeneration = 1L, session = 1L, commitId = 1L, targetMs = 4_000L)

    private fun video(id: Long) = VideoItemEntity(
        id = id,
        relativePath = "dir/$id.mp4",
        fileName = "$id.mp4",
        fileSize = 1L,
    )

    private fun positionInfo(positionMs: Long) = positionInfo(null, positionMs)

    /** [uri] null models an event with no media item (the common case in this listener's tests). */
    private fun positionInfo(uri: String?, positionMs: Long) = Player.PositionInfo(
        /* windowUid = */ null,
        /* windowIndex = */ 0,
        /* mediaItem = */ uri?.let(MediaItem::fromUri),
        /* periodUid = */ null,
        /* periodIndex = */ 0,
        /* positionMs = */ positionMs,
        /* contentPositionMs = */ positionMs,
        /* adGroupIndex = */ -1,
        /* adIndexInAdGroup = */ -1,
    )

    private companion object {
        const val POSITION_MS = 1_000L
        const val DURATION_MS = 10_000L
    }
}

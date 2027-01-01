package cn.vectory.syncplayer.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.util.Log
import android.view.Window
import androidx.annotation.OptIn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.OrientationPreference
import cn.vectory.syncplayer.domain.sync.safeErrorDetail
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.ui.gesture.CancelReason
import kotlinx.coroutines.delay

/**
 * Stable references the engine listener reads. Created once by [PlayerScreen] from objects that
 * live as long as the composition (the engine, the ViewModel, the gesture view, the seek-commit
 * listener) and from [session], which holds the same [androidx.compose.runtime.MutableState]
 * objects [PlayerScreen] declared — so `currentMediaId`, `pendingAutoplay` and `isExiting` are
 * read and written at event time, never captured as a stale value.
 */
internal class PlayerEngineDeps(
    val exoPlayer: ExoPlayer,
    val viewModel: PlayerViewModel,
    val gestureView: GesturePlayerView,
    val seekCommitListener: SeekCommitListener,
    val session: PlayerSessionState,
)

/** The [PlayerScreen] closure the engine listener calls when playback must exit. */
internal class PlayerEngineCallbacks(
    val onExit: () -> Unit,
)

/**
 * The engine listener of the player. Its identity is owned by [PlayerScreen]
 * (`remember { createPlayerListener(deps, callbacks) }`, keyless), so this factory must stay a
 * pure function of its arguments: no composition, no `remember`.
 */
internal fun createPlayerListener(
    deps: PlayerEngineDeps,
    callbacks: PlayerEngineCallbacks,
): Player.Listener {
    val exoPlayer = deps.exoPlayer
    val viewModel = deps.viewModel
    val gestureView = deps.gestureView
    val seekCommitListener = deps.seekCommitListener
    val session = deps.session
    val currentOnExit = callbacks.onExit
    return object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            autoplayIntentAfterSystemPauseChange(playWhenReady, reason)?.let {
                session.pendingAutoplay.value = it
                if (!playWhenReady) gestureView.cancelActiveGesture(CancelReason.LifecycleStopped)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val playerPos = exoPlayer.currentPosition.coerceAtLeast(0)
            val playerDur = exoPlayer.duration.coerceAtLeast(0)
            session.currentMediaId.value?.let { viewModel.updatePlaybackProgress(playerPos, playerDur, videoId = it) }
            if (playbackState == Player.STATE_IDLE) seekCommitListener.terminate(playerPos)

            val binding = validEngineBinding(deps)
            val isEnded = playbackState == Player.STATE_ENDED && exoPlayer.playbackState == Player.STATE_ENDED
            if (isEnded && binding != null && session.engineSession.tryAcceptEof(binding)) {
                gestureView.interactionEnabled = false
                gestureView.cancelActiveGesture(CancelReason.MediaChanged)
                val nextId = viewModel.getNextVideoId()
                if (nextId != null) {
                    session.pendingAutoplay.value =
                        determineAutoplayAfterSwitch(MediaSwitchReason.EOF, exoPlayer.playWhenReady)
                    viewModel.updateAutoSwitchTime()
                    viewModel.saveProgress(playerPos, playerDur, videoId = binding.mediaId)
                    exoPlayer.pause()
                    viewModel.loadVideo(nextId)
                } else {
                    if (!session.isExiting.value) {
                        session.isExiting.value = true
                        currentOnExit()
                    }
                }
            }
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            viewModel.setPlaying(playing)
        }

        @OptIn(UnstableApi::class)
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            val eventUri = newPosition.mediaItem?.localConfiguration?.uri
            if (eventUri != null && eventUri != exoPlayer.currentMediaItem?.localConfiguration?.uri) return
            if (validEngineBinding(deps) == null) return
            val isSeekReason = reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            if (isSeekReason) {
                seekCommitListener.onPositionDiscontinuity(oldPosition, newPosition, reason)
            } else {
                session.currentMediaId.value?.let { mediaId ->
                    viewModel.updatePlaybackProgress(
                        newPosition.positionMs, exoPlayer.duration.coerceAtLeast(0), videoId = mediaId,
                    )
                }
            }
            // AND-064: keep the gesture-seek base in sync on any real seek —
            // the poller only writes it while playing, so a paused scrub/±10s
            // left a stale anchor for the next gesture. Skip while a gesture
            // is active (the base is intentionally frozen mid-drag).
            if (!gestureView.isGestureSeeking) {
                gestureView.currentPosition = newPosition.positionMs.coerceAtLeast(0)
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // Log raw error for developer diagnostics only; never surface
            // error.message to the UI (it may carry URI/path/provider details).
            // AND-085: structured token only — PlaybackException.message can carry URI/provider details.
            Log.e("PlayerScreen", "Playback error: ${safeErrorDetail(error)}")
            gestureView.cancelActiveGesture(CancelReason.EngineError)
            viewModel.onPlayerError()
            seekCommitListener.terminate(exoPlayer.currentPosition)
        }
    }
}

private fun validEngineBinding(deps: PlayerEngineDeps): EngineBinding? {
    val binding = deps.session.engineSession.current ?: return null
    val state = deps.viewModel.uiState.value
    if (state.isLoadingVideo || state.loadFailure != null) return null
    val uri = deps.exoPlayer.currentMediaItem?.localConfiguration?.uri
    return binding.takeIf {
        state.videoItem?.id == it.mediaId &&
            deps.session.currentMediaId.value == it.mediaId &&
            uri == MediaUris.mediaUri(it.mediaId)
    }
}

/**
 * Registers the seek-commit router and the engine listener for the lifetime of the composition
 * that owns [exoPlayer]. On dispose the seek session is terminated and both registrations are
 * released in the reverse order they were taken.
 */
@Composable
internal fun PlayerEngineEffect(
    exoPlayer: ExoPlayer,
    seekCommitListener: SeekCommitListener,
    playerListener: Player.Listener,
) {
    DisposableEffect(exoPlayer) {
        SeekCommitRouter.register(exoPlayer, seekCommitListener)
        exoPlayer.addListener(playerListener)
        onDispose {
            SeekCommitRouter.unregister(exoPlayer)
            seekCommitListener.terminate(exoPlayer.currentPosition)
            seekCommitListener.close()
            exoPlayer.removeListener(playerListener)
        }
    }
}

/**
 * The 200 ms progress poll: feeds the ViewModel's playback progress (and the gesture view's
 * position base, unless a gesture seek is in flight or settling), and writes a Room checkpoint
 * every 30 s. Keyed on the composition's `isPlaying`, but that snapshot freezes at `true` once
 * `collectAsStateWithLifecycle` stops on ON_STOP — so the loop checks the live player
 * (AND-063) and dies when playback actually stops, instead of waking every 200 ms and writing
 * Room every 30 s from the background. The loop also outlives recompositions, so
 * [isGestureSeeking] is held in a `rememberUpdatedState` and read live: a gesture that starts
 * while the poll is running freezes the position base without restarting the poll.
 */
@Composable
internal fun PlayerProgressPollEffect(
    isPlaying: Boolean,
    isGestureSeeking: Boolean,
    exoPlayer: ExoPlayer,
    gestureView: GesturePlayerView,
    viewModel: PlayerViewModel,
    currentMediaId: () -> Long?,
) {
    val currentIsGestureSeeking by rememberUpdatedState(isGestureSeeking)
    LaunchedEffect(isPlaying) {
        if (isPlaying) {
            var lastCheckpointMs = System.currentTimeMillis()
            while (true) {
                if (!exoPlayer.isPlaying) break
                val playerPos = exoPlayer.currentPosition.coerceAtLeast(0)
                val playerDur = exoPlayer.duration.coerceAtLeast(0)
                gestureView.videoDuration = playerDur

                // Don't update gestureView.currentPosition during gesture seek —
                // it would cause the seek target to drift since GesturePlayerView
                // uses currentPosition as the base for offset calculation.
                if (!currentIsGestureSeeking && viewModel.seekPresentation.value.phase != SeekPhase.Settling) {
                    gestureView.currentPosition = playerPos
                }
                val mediaId = currentMediaId()
                if (mediaId != null) viewModel.updatePlaybackProgress(playerPos, playerDur, videoId = mediaId)

                val now = System.currentTimeMillis()
                if (now - lastCheckpointMs >= 30_000L) {
                    lastCheckpointMs = now
                    if (mediaId != null) viewModel.saveProgress(playerPos, playerDur, videoId = mediaId)
                }
                delay(200L)
            }
        }
    }
}

/**
 * The activity lifecycle observer: ON_STOP pauses playback, clears the autoplay intent and
 * persists progress at once (AND-001 — recents swipe and screen-off never run the composition's
 * dispose save, and `viewModelScope` may already be cancelled by then). Keyed on the lifecycle
 * so the observer follows it; [currentMediaId] and [session] are read at event time.
 */
@Composable
internal fun PlayerStopObserver(
    lifecycle: Lifecycle,
    exoPlayer: ExoPlayer,
    viewModel: PlayerViewModel,
    session: PlayerSessionState,
    gestureView: GesturePlayerView,
) {
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                gestureView.cancelActiveGesture(CancelReason.LifecycleStopped)
                exoPlayer.pause()
                session.pendingAutoplay.value = false
                // AND-001: persist progress immediately when the app stops
                // (recents swipe, screen-off interruptions). The
                // composition's onDispose save may never run on those
                // paths, and viewModelScope may already be cancelled.
                session.currentMediaId.value?.let { mediaId ->
                    viewModel.saveProgress(
                        exoPlayer.currentPosition.coerceAtLeast(0),
                        exoPlayer.duration.coerceAtLeast(0),
                        videoId = mediaId,
                    )
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

/**
 * Owns the window for the lifetime of the player composition: on enter it remembers the
 * system brightness and hides the system bars (swipe reveals them transiently); on dispose —
 * and only there — it restores brightness and the bars, saves progress for the media that is
 * current *at dispose time*, detaches the view and releases the player, then releases the
 * requested orientation. [currentMediaId] is read late for the same reason.
 */
@Composable
internal fun PlayerWindowEffect(
    activity: Activity,
    window: Window,
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    gestureView: GesturePlayerView,
    currentMediaId: () -> Long?,
    engineSession: PlayerEngineSession? = null,
) {
    DisposableEffect(Unit) {
        val originalBrightness = window.attributes.screenBrightness
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            // Re-read activity.window at dispose time instead of reusing the
            // window captured at composition — that reference can be stale if
            // the window has been re-attached between composition and dispose.
            val w = activity.window
            // Always write the entry value back, including "no override" (-1): a brightness
            // gesture may have set an override, and leaving it behind would pin the whole app
            // to the gesture's brightness until the process dies.
            val attrs = w.attributes
            attrs.screenBrightness = originalBrightness
            w.attributes = attrs
            val restoreController = WindowCompat.getInsetsController(w, w.decorView)
            restoreController.show(WindowInsetsCompat.Type.systemBars())
            restoreController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            currentMediaId()?.let { mediaId ->
                viewModel.saveProgress(
                    exoPlayer.currentPosition,
                    exoPlayer.duration.coerceAtLeast(0),
                    videoId = mediaId,
                )
            }
            gestureView.cancelActiveGesture(CancelReason.Exiting)
            engineSession?.invalidate()
            gestureView.getPlayerView().player = null
            exoPlayer.release()
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

/**
 * Resolves the requested orientation from the current video's aspect and the orientation
 * preference; a missing item releases it to the system. Keyed on exactly those three values.
 */
@Composable
internal fun PlayerOrientationEffect(
    activity: Activity,
    viewModel: PlayerViewModel,
    isFullscreen: Boolean,
    videoItem: VideoItemEntity?,
    orientationPreference: OrientationPreference?,
) {
    LaunchedEffect(isFullscreen, videoItem, orientationPreference) {
        activity.requestedOrientation = if (videoItem != null) {
            viewModel.resolveOrientation(videoItem.width, videoItem.height)
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

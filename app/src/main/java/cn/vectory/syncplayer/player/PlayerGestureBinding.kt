package cn.vectory.syncplayer.player

import android.content.Context
import android.media.AudioManager
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.player.GesturePlayerView.DoubleTapZone
import cn.vectory.syncplayer.ui.gesture.CancelReason

/**
 * Stable references the gesture listener reads. Created once by [PlayerScreen] from objects that
 * live as long as the composition (the engine, the ViewModel, the window) and from state
 * holders, so the listener never caches a stale plain value:
 *  - [context], [window], [exoPlayer], [viewModel]: single instances for the whole composition.
 *  - [uiState]: a `rememberUpdatedState` — read `.value` at event time, never a snapshot.
 *  - [rippleEvent], [pendingUndoId], [pendingUndoTrigger]: state holders the listener writes and
 *    the layout / snackbar effect read.
 */
internal data class GestureBindingDeps(
    val context: Context,
    val window: Window,
    val exoPlayer: ExoPlayer,
    val viewModel: PlayerViewModel,
    val uiState: State<PlayerUiState>,
    val rippleEvent: MutableState<RippleEvent?>,
    val pendingUndoId: MutableState<Long?>,
    val pendingUndoTrigger: MutableIntState,
    val gestureView: GesturePlayerView? = null,
)

/** The [PlayerScreen] closures the gesture listener calls; they capture only stable references. */
internal class PlayerActions(
    val togglePlay: () -> Unit,
    val switchToVideo: (targetId: Long, overlay: PlayerOverlay) -> Unit,
    val doExit: () -> Unit,
)

/**
 * The gesture listener of the player. Its identity is owned by [PlayerScreen]
 * (`remember { createGestureListener(deps, actions) }`, keyless), so this factory must stay a
 * pure function of its arguments: no composition, no `remember`.
 */
internal fun createGestureListener(
    deps: GestureBindingDeps,
    actions: PlayerActions,
): GesturePlayerView.GestureListener {
    val context = deps.context
    val window = deps.window
    val exoPlayer = deps.exoPlayer
    val viewModel = deps.viewModel
    val uiStateRef = deps.uiState
    val rippleEvent = deps.rippleEvent
    val pendingUndoId = deps.pendingUndoId
    val pendingUndoTrigger = deps.pendingUndoTrigger
    return object : GesturePlayerView.GestureListener {
        private var boostMultiplier = 2.0f
        override fun onSpeedUpChanged(speedUp: Boolean) {
            viewModel.setLongPressing(speedUp)
            if (speedUp) {
                exoPlayer.playbackParameters = PlaybackParameters(boostMultiplier)
            } else {
                exoPlayer.playbackParameters = PlaybackParameters(uiStateRef.value.playbackSpeed)
            }
        }

        private var frozenDurationMs = 0L

        override fun onSeekTo(offsetMs: Long, basePositionMs: Long) {
            // AND-014: commit from the FROZEN gesture-start base — never
            // exoPlayer.currentPosition, which keeps advancing while the
            // finger is down and would make the committed target overshoot
            // what the seek overlay previewed.
            val targetMs = (basePositionMs + offsetMs)
                .coerceIn(0L, frozenDurationMs)
            viewModel.onGestureSeekFinished(targetMs, gestureSession)?.let {
                performPresentedSeek(viewModel, exoPlayer, it)
            }
        }

        private var gestureSession = -1L
        private var initialVolume = 0
        override fun onSeekStarted(anchorMs: Long) {
            frozenDurationMs = deps.gestureView?.frozenSeekDurationMs ?: exoPlayer.duration.coerceAtLeast(0L)
            gestureSession = viewModel.onGestureSeekStarted(anchorMs, frozenDurationMs)
        }

        override fun onSeekCancelled() {
            viewModel.onGestureSeekCancelled(gestureSession)
        }

        override fun onVolumeGestureStart() {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }

        override fun onVolumeChanged(totalDelta: Float) {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maxVolume <= 0) return
            val newVolume = (initialVolume + (totalDelta * maxVolume).toInt()).coerceIn(0, maxVolume)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume, 0)
            val percent = (newVolume * 100 / maxVolume).coerceIn(0, 100)
            viewModel.showOverlay(PlayerOverlay.Volume(percent))
        }

        override fun onBrightnessChanged(delta: Float) {
            val attrs = window.attributes
            val current = if (attrs.screenBrightness < 0) 0.5f else attrs.screenBrightness
            val newBrightness = (current + delta).coerceIn(0f, 1f)
            attrs.screenBrightness = newBrightness
            window.attributes = attrs
            val percent = (newBrightness * 100).toInt()
            viewModel.showOverlay(PlayerOverlay.Brightness(percent))
        }

        override fun onDoubleTap(zone: DoubleTapZone, xFraction: Float, yFraction: Float) {
            rippleEvent.value = RippleEvent(
                sequence = (rippleEvent.value?.sequence ?: 0L) + 1L,
                xFraction = xFraction,
                yFraction = yFraction,
            )
            val s = uiStateRef.value
            when (zone) {
                DoubleTapZone.PREVIOUS -> {
                    val prevId = viewModel.getPrevVideoId()
                    if (prevId != null) {
                        actions.switchToVideo(prevId, PlayerOverlay.Previous)
                    } else {
                        viewModel.showOverlay(PlayerOverlay.NoPrevious)
                    }
                }
                DoubleTapZone.NEXT -> {
                    val now = System.currentTimeMillis()
                    if (now - s.lastAutoSwitchTime < 500L) return
                    val nextId = viewModel.getNextVideoId()
                    if (nextId != null) {
                        actions.switchToVideo(nextId, PlayerOverlay.Next)
                    } else {
                        viewModel.showOverlay(PlayerOverlay.NoNext)
                    }
                }
                DoubleTapZone.CENTER_TOP -> {
                    actions.togglePlay()
                }
                DoubleTapZone.CENTER_BOTTOM -> {
                    if (s.quickRecycle) {
                        val wasTrashed = s.playbackRecord?.isTrashed ?: false
                        // Defer the Snackbar trigger until the async toggle succeeds.
                        // The callback receives the FIXED video id captured at call time —
                        // even if the user double-taps "next" before the toggle completes,
                        // pendingUndoId will hold the original video, so the Snackbar can
                        // never undo a toggle on the new (different) video.
                        viewModel.toggleTrashed { completedId ->
                            viewModel.showOverlay(PlayerOverlay.TrashAction(!wasTrashed))
                            pendingUndoId.value = completedId
                            pendingUndoTrigger.intValue++
                        }
                    } else {
                        actions.togglePlay()
                    }
                }
            }
        }

        override fun onSeekOverlay(positionMs: Long, durationMs: Long) {
            viewModel.onGestureSeekChanged(positionMs, durationMs, gestureSession)
        }

        override fun onLongPressSpeedOverlay(multiplier: Float) {
            boostMultiplier = multiplier
            viewModel.setSpeedOverlay(multiplier)
        }

        override fun onHideOverlay() {
            viewModel.setSpeedOverlay(null)
        }

        override fun onEdgeBack() {
            actions.doExit()
        }
    }
}

/**
 * Binds the gesture listener to the view. The binding is owned by the effect: on dispose the
 * seek gesture is cancelled and every callback is released, so a re-bound view never keeps a
 * listener from a previous composition.
 */
@Composable
internal fun GestureBindingEffect(
    gestureView: GesturePlayerView,
    gestureListener: GesturePlayerView.GestureListener,
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
) {
    DisposableEffect(gestureView, gestureListener) {
        gestureView.setOnSingleTapCallback {
            viewModel.toggleControls()
        }
        gestureView.gestureListener = gestureListener
        gestureView.positionProvider = { exoPlayer.currentPosition.coerceAtLeast(0L) }
        gestureView.durationProvider = { exoPlayer.duration.coerceAtLeast(0L) }
        gestureView.seekPrecisionProvider = { viewModel.seekPresentation.value.precision.factor }
        gestureView.edgeBackEnabled = true
        onDispose {
            gestureView.cancelActiveGesture(CancelReason.Detached)
            viewModel.cancelSeek()
            gestureView.positionProvider = null
            gestureView.durationProvider = null
            gestureView.seekPrecisionProvider = null
            gestureView.setOnSingleTapCallback(null)
            gestureView.gestureListener = null
        }
    }
}

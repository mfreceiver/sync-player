package cn.vectory.syncplayer.player

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.ui.components.showTrashUndoSnackbar
import kotlin.math.pow

/**
 * Side-effect-only feedback of the player screen. None of these composables owns state: every
 * effect keys on the exact values the caller passes, so hoisting them out of [PlayerScreen]
 * does not change when they (re)launch.
 */

/** Pushes the replay-gain volume and the playback speed onto the engine. */
@Composable
internal fun PlayerParameterEffects(
    exoPlayer: ExoPlayer,
    gainDb: Float,
    playbackSpeed: Float,
    isLongPressing: Boolean,
) {
    LaunchedEffect(gainDb) {
        val linear = 10f.pow(gainDb / 20f)
        exoPlayer.volume = linear.coerceIn(0f, 2f)
    }

    LaunchedEffect(playbackSpeed, isLongPressing) {
        if (!isLongPressing) {
            exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
        }
    }
}

/**
 * Dismisses the settings popup once the controls hide or the current video goes away.
 * Keys on the video id only, mirroring the composition it replaced.
 */
@Composable
internal fun PlayerSettingsPopupGuard(
    showSettingsPopup: Boolean,
    showControls: Boolean,
    videoId: Long?,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(showControls, videoId) {
        if (showSettingsPopup && (!showControls || videoId == null)) {
            onDismiss()
        }
    }
}

/**
 * Shows the undo snackbar ONLY after the async trash toggle succeeded (the trigger is
 * incremented inside the toggle's onSuccess callback, not at call time). This ensures a
 * failed toggle never produces a misleading "moved to trash" Snackbar.
 * [pendingUndoId] is the FIXED video id captured at toggle time (returned by the ViewModel
 * callback) and used as expectedId so a stale Snackbar (e.g. from an earlier video after a
 * double-tap next) never undoes a newer toggle. If the trigger fired but the id is null
 * (defensive), do nothing rather than call undo with a null expectedId (which would undo a
 * newer unrelated operation).
 */
@Composable
internal fun PlayerUndoSnackbarEffect(
    pendingUndoTrigger: Int,
    pendingUndoId: Long?,
    snackbarHostState: SnackbarHostState,
    onUndo: suspend (expectedId: Long) -> UndoResult,
) {
    // Resolve strings outside the suspend context of LaunchedEffect.
    val undoTrashMessage = stringResource(R.string.undo_trash_message)
    val undoActionLabel = stringResource(R.string.undo_action)
    val undoFailedMessage = stringResource(R.string.undo_failed_message)

    LaunchedEffect(pendingUndoTrigger) {
        if (pendingUndoTrigger > 0) {
            val expectedId = pendingUndoId ?: return@LaunchedEffect
            val result = snackbarHostState.showTrashUndoSnackbar(
                message = undoTrashMessage,
                actionLabel = undoActionLabel,
            )
            when (result) {
                SnackbarResult.ActionPerformed -> {
                    // expectedId protection: only undo if this operation is still the current one.
                    val undoResult = onUndo(expectedId)
                    if (undoResult is UndoResult.Failed) {
                        snackbarHostState.showSnackbar(undoFailedMessage)
                    }
                }
                SnackbarResult.Dismissed -> {
                    // Trash toggle is already applied; nothing to commit.
                }
            }
        }
    }
}

/**
 * Surfaces toggle/delete failures (resolved message already localized by the ViewModel;
 * no underlying path/id/message leaks) and clears the event once the snackbar is done,
 * even when the effect is cancelled.
 */
@Composable
internal fun PlayerErrorSnackbarEffect(
    error: ErrorEvent?,
    snackbarHostState: SnackbarHostState,
    clearError: (expectedSeq: Long) -> Unit,
) {
    error?.let { ev ->
        LaunchedEffect(ev.seq) {
            try {
                snackbarHostState.showSnackbar(ev.message)
            } finally {
                clearError(ev.seq)
            }
        }
    }
}

package cn.vectory.syncplayer.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import kotlinx.coroutines.flow.StateFlow

/**
 * State-less layout of the player screen: every value is hoisted, nothing here owns state
 * or talks to the engine on its own. The composables mirror the root [Box] slots of
 * [PlayerScreen] in composition order: top chrome, bottom chrome, settings modal, preview
 * layer, and the error overlay (always last so it intercepts touches).
 */

/** Title row shown while player controls are visible. */
@Composable
internal fun BoxScope.PlayerTopChrome(fileName: String, visible: Boolean, onExit: () -> Unit) {
    AuroraTopRow(
        fileName = fileName,
        visible = visible,
        onExit = onExit,
    )
}

/**
 * Bottom-aligned chrome (progress zone + optional control row) and the minimized progress
 * bar. The wrapper [Box] reports its measured height (which INCLUDES the navigation-bars
 * padding applied by [AuroraBottomArea]) through [onBottomChromeHeight] so the seek preview
 * host can anchor the coarse preview above it; consumers must not add the inset again.
 */
@Composable
internal fun BoxScope.PlayerBottomChrome(
    chromeVisibility: AuroraChromeVisibility,
    seekSource: SeekSource,
    durationMs: Long,
    isPlaying: Boolean,
    onOpenSettings: () -> Unit,
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onRotate: () -> Unit,
    onPreviousVideo: () -> Unit,
    onNextVideo: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onBottomChromeHeight: (Int) -> Unit,
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
) {
    AuroraBottomChrome(
        visible = chromeVisibility.showProgressZone || chromeVisibility.showControlRow,
        modifier = Modifier.align(Alignment.BottomCenter),
    ) {
        Box(
            modifier = Modifier
                // Measured (never guessed) bottom-chrome height — fed to the seek
                // preview host so the coarse preview anchors above the progress
                // zone in both visibility cases (with/without control row) and
                // both orientations. This wrapper measurement INCLUDES
                // AuroraBottomArea's navigationBarsPadding(), so consumers must
                // not add the nav-bar inset again.
                .onSizeChanged { onBottomChromeHeight(it.height) },
        ) {
            val gestureSeekState by viewModel.gestureSeekState.collectAsStateWithLifecycle()
            AuroraBottomArea(
                visibility = chromeVisibility,
                viewModel = viewModel,
                exoPlayer = exoPlayer,
                seekSource = seekSource,
                durationMs = durationMs,
                gesturePositionMs = gestureSeekState.targetMs,
                isPlaying = isPlaying,
                onOpenSettings = onOpenSettings,
                onBack10 = onBack10,
                onForward10 = onForward10,
                onRotate = onRotate,
                onPreviousVideo = onPreviousVideo,
                onNextVideo = onNextVideo,
                onTogglePlay = onTogglePlay,
            )
        }
    }

    if (chromeVisibility.showMinimizedProgress) {
        Box(modifier = Modifier.align(Alignment.BottomCenter)) {
            AuroraMinimizedProgressBar(
                viewModel = viewModel,
                durationMs = durationMs,
                onSeekBy = onSeekBy,
            )
        }
    }
}

/** Hosts the settings sheet; every value and callback is owned by the caller. */
@Composable
internal fun PlayerSettingsModalHost(
    showSettingsPopup: Boolean,
    isFullscreen: Boolean,
    showControls: Boolean,
    videoId: Long?,
    playbackSpeed: Float,
    isTrashed: Boolean,
    errorSequence: Long?,
    onDismiss: () -> Unit,
    onDirectionChange: (Boolean) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onToggleTrash: ((Long) -> Unit) -> Boolean,
    onTrashSucceeded: (Long) -> Unit,
) {
    AuroraSettingsModal(
        visible = showSettingsPopup,
        isFullscreen = isFullscreen,
        showControls = showControls,
        videoId = videoId,
        playbackSpeed = playbackSpeed,
        isTrashed = isTrashed,
        errorSequence = errorSequence,
        onDismiss = onDismiss,
        onDirectionChange = onDirectionChange,
        onSpeedChange = onSpeedChange,
        onToggleTrash = onToggleTrash,
        onTrashSucceeded = onTrashSucceeded,
    )
}

/**
 * Seek previews (coarse + fine scrub magnifier), the overlay pill / speed pill, the double-tap
 * ripple and the snackbar host, in that composition order.
 */
@Composable
internal fun BoxScope.PlayerPreviewLayer(
    seekSource: SeekSource,
    progressScrubState: StateFlow<ProgressScrubUiState>,
    durationMs: Long,
    bottomChromeHeightPx: Int,
    videoUri: String?,
    previewExtractor: SeekPreviewExtractor,
    viewModel: PlayerViewModel,
    overlayState: PlayerOverlayUiState,
    rippleEvent: RippleEvent?,
    snackbarHostState: SnackbarHostState,
    onStep: (Long) -> Unit,
) {
    val gestureSeekState by viewModel.gestureSeekState.collectAsStateWithLifecycle()
    AuroraSeekPreviewHost(
        seekSource = seekSource,
        progressScrubState = progressScrubState,
        gesturePositionMs = gestureSeekState.targetMs,
        durationMs = durationMs,
        bottomChromeHeightPx = bottomChromeHeightPx,
        videoUri = videoUri,
        previewExtractor = previewExtractor,
        viewModel = viewModel,
        onStep = onStep,
    )
    val speedOverlayMultiplier = overlayState.speedMultiplier
    if (speedOverlayMultiplier != null) {
        AuroraSpeedPill(speedOverlayMultiplier)
    } else {
        AuroraPill(overlayState.overlay)
    }
    DoubleTapRipple(rippleEvent)

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter)
    )
}

/**
 * Full-screen blocking overlay for a player error. Must stay the LAST child of the player
 * root [Box]: it swallows every touch ([pointerInput] with an empty gesture handler) while
 * the engine is in an error state.
 */
@Composable
internal fun PlayerErrorOverlay(onClose: () -> Unit, onRetry: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.7f))
            .pointerInput(Unit) {
                detectTapGestures { }
            },
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(32.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(48.dp)
            )
            Text(
                text = stringResource(R.string.player_error_generic),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = onClose
                ) {
                    Text(stringResource(R.string.common_close), color = Color.White)
                }
                Button(
                    onClick = onRetry
                ) {
                    Text(stringResource(R.string.common_retry))
                }
            }
        }
    }
}

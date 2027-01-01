package cn.vectory.syncplayer.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.MediaFeedbackTokens
import cn.vectory.syncplayer.ui.components.MediaTopFeedbackAnimated
import cn.vectory.syncplayer.ui.components.mediaTopFeedbackOffset
import cn.vectory.syncplayer.ui.glass.GlassTokens

/**
 * State-less layout of the player screen: every value is hoisted, nothing here owns state
 * or talks to the engine on its own. The composables mirror the root [Box] slots of
 * [PlayerScreen] in composition order: top chrome, bottom chrome, settings modal, feedback
 * layer, and the error overlay (always last so it intercepts touches).
 */

/** Title row shown while player controls are visible. */
@Composable
internal fun BoxScope.PlayerTopChrome(
    fileName: String,
    visible: Boolean,
    onHeightChanged: (Int) -> Unit = {},
    onExit: () -> Unit,
) {
    AuroraTopRow(
        fileName = fileName,
        visible = visible,
        onHeightChanged = onHeightChanged,
        onExit = onExit,
    )
}

/**
 * Bottom-aligned chrome (progress zone + optional control row) and the minimized progress
 * bar.
 */
@Composable
internal fun BoxScope.PlayerBottomChrome(
    chromeVisibility: AuroraChromeVisibility,
    durationMs: Long,
    isPlaying: Boolean,
    onOpenSettings: () -> Unit,
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onRotate: () -> Unit,
    onPreviousVideo: (() -> Unit)?,
    onNextVideo: (() -> Unit)?,
    speedMenu: Boolean,
    onSpeedMenu: (Boolean) -> Unit,
    onTogglePlay: () -> Unit,
    onSeekBy: (Long) -> Unit,
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    onHeightChanged: (Int) -> Unit = {},
) {
    AuroraBottomChrome(
        visible = chromeVisibility.showProgressZone || chromeVisibility.showControlRow,
        modifier = Modifier.align(Alignment.BottomCenter),
        onHeightChanged = onHeightChanged,
    ) {
        AuroraBottomArea(
            visibility = chromeVisibility,
            viewModel = viewModel,
            exoPlayer = exoPlayer,
            durationMs = durationMs,
            isPlaying = isPlaying,
            onOpenSettings = onOpenSettings,
            onBack10 = onBack10,
            onForward10 = onForward10,
            onRotate = onRotate,
            speedMenu = speedMenu,
            onSpeedMenu = onSpeedMenu,
            onPreviousVideo = onPreviousVideo,
            onNextVideo = onNextVideo,
            onTogglePlay = onTogglePlay,
        )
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
    autoHide: Boolean,
    onAutoHide: (Boolean) -> Unit,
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
        autoHide = autoHide,
        onAutoHide = onAutoHide,
        isTrashed = isTrashed,
        errorSequence = errorSequence,
        onDismiss = onDismiss,
        onDirectionChange = onDirectionChange,
        onSpeedChange = onSpeedChange,
        onToggleTrash = onToggleTrash,
        onTrashSucceeded = onTrashSucceeded,
    )
}

@Composable
internal fun BoxScope.PlayerFeedbackLayer(
    overlayState: PlayerOverlayUiState,
    rippleEvent: RippleEvent?,
    snackbarHostState: SnackbarHostState,
    controlsVisible: Boolean = true,
    topBarHeightPx: Int = -1,
    bottomChromeVisible: Boolean = false,
    bottomChromeHeightPx: Int = 0,
) {
    val speedMultiplier = overlayState.speedMultiplier
    val topOverlay = overlayState.overlay?.takeUnless(::isSidePlayerOverlay)
    val sideOverlay = overlayState.overlay?.takeIf(::isSidePlayerOverlay)
    var retainedSpeed by remember { mutableStateOf(speedMultiplier ?: 2f) }
    var retainedTopOverlay by remember { mutableStateOf<PlayerOverlay?>(null) }
    SideEffect {
        if (speedMultiplier != null) retainedSpeed = speedMultiplier
        if (topOverlay != null) retainedTopOverlay = topOverlay
    }

    Row(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .mediaTopFeedbackOffset(controlsVisible, topBarHeightPx),
        horizontalArrangement = Arrangement.spacedBy(MediaFeedbackTokens.ContentGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MediaTopFeedbackAnimated(visible = speedMultiplier != null) {
            AuroraSpeedPillContent(retainedSpeed)
        }
        MediaTopFeedbackAnimated(visible = topOverlay != null) {
            retainedTopOverlay?.let { AuroraTopOverlayContent(it) }
        }
    }

    AuroraSideOverlay(sideOverlay)
    DoubleTapRipple(rippleEvent)

    val density = LocalDensity.current.density.coerceAtLeast(0.01f)
    val snackbarModifier = Modifier
        .align(Alignment.BottomCenter)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .padding(horizontal = GlassTokens.gutter)
        .let { base ->
            if (bottomChromeVisible && bottomChromeHeightPx > 0) {
                base.padding(bottom = (bottomChromeHeightPx / density).dp + GlassTokens.gap)
            } else {
                base.navigationBarsPadding().padding(bottom = GlassTokens.gap)
            }
        }
        .testTag("player_snackbar_host")

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = snackbarModifier,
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

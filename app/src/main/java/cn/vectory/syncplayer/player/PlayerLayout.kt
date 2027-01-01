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
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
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

private val TopFeedbackStackGap = 6.dp

internal enum class PlayerChromeSlot { BottomChrome, MinimizedProgress }

internal fun resolvePlayerSnackbarBottomOffsetPx(
    bottomChromeHeightPx: Int,
    hasMinimizedProgress: Boolean,
    navBottomPx: Int,
    minProgressLinePx: Int,
    barGapPx: Int,
): Int {
    val clearancePx = when {
        bottomChromeHeightPx > 0 -> maxOf(bottomChromeHeightPx, navBottomPx)
        hasMinimizedProgress -> maxOf(minProgressLinePx, navBottomPx)
        else -> navBottomPx
    }
    return clearancePx + barGapPx
}

/**
 * Coordinates player chrome, settings modal, feedback overlays, and snackbar placement in a
 * single layout pass so first frame, rotation, large fonts, exit fades, and seek wakeups
 * never suffer a 1-frame stale offset or double-counted navigation bar inset.
 */
@Composable
internal fun PlayerScreenChromeLayout(
    overlayState: PlayerOverlayUiState,
    rippleEvent: RippleEvent?,
    snackbarHostState: SnackbarHostState,
    topChrome: @Composable () -> Unit,
    bottomChrome: @Composable () -> Unit,
    settingsModal: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeTopInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
    val navInsets = WindowInsets.navigationBars
    val topOverlay = overlayState.overlay?.takeUnless(::isSidePlayerOverlay)
    val sideOverlay = overlayState.overlay?.takeIf(::isSidePlayerOverlay)
    Layout(
        contents = listOf(
            topChrome,
            bottomChrome,
            settingsModal,
            { PlayerTopFeedbackCluster(overlayState.speedMultiplier, topOverlay) },
            { AuroraSideOverlay(sideOverlay) },
            { DoubleTapRipple(rippleEvent) },
            { PlayerSnackbarHost(snackbarHostState) },
        ),
        modifier = modifier.fillMaxSize(),
    ) { groups, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val topPlaceable = groups[0].firstOrNull()?.measure(loose)
        val bottomPlaceable = groups[1]
            .firstOrNull { it.layoutId == PlayerChromeSlot.BottomChrome }?.measure(loose)
        val minimizedPlaceable = groups[1]
            .firstOrNull { it.layoutId == PlayerChromeSlot.MinimizedProgress }?.measure(loose)
        val settingsPlaceable = groups[2].firstOrNull()?.measure(constraints)
        val topFbPlaceable = groups[3].firstOrNull()?.measure(loose)
        val sidePlaceable = groups[4].firstOrNull()?.measure(constraints)
        val ripplePlaceable = groups[5].firstOrNull()?.measure(constraints)
        val snackPlaceable = groups[6].firstOrNull()?.measure(loose)

        val topBarBottomPx = topPlaceable?.height ?: 0
        val barGapPx = MediaFeedbackTokens.BarGap.roundToPx()
        val topFbY = if (topBarBottomPx > 0) {
            topBarBottomPx + barGapPx
        } else {
            safeTopInsets.getTop(this) + MediaFeedbackTokens.CompactTopMargin.roundToPx()
        }
        val snackBottomOffsetPx = resolvePlayerSnackbarBottomOffsetPx(
            bottomChromeHeightPx = bottomPlaceable?.height ?: 0,
            hasMinimizedProgress = minimizedPlaceable != null,
            navBottomPx = navInsets.getBottom(this),
            minProgressLinePx = AuroraTokens.AuroraMinProgressHeight.roundToPx(),
            barGapPx = barGapPx,
        )

        val width = constraints.maxWidth
        val height = constraints.maxHeight
        layout(width, height) {
            topPlaceable?.placeRelative(0, 0, zIndex = 1f)
            bottomPlaceable?.let { it.placeRelative(0, height - it.height, zIndex = 1f) }
            minimizedPlaceable?.let { it.placeRelative(0, height - it.height, zIndex = 1f) }
            settingsPlaceable?.placeRelative(0, 0, zIndex = 2f)
            topFbPlaceable?.let { it.placeRelative((width - it.width) / 2, topFbY, zIndex = 3f) }
            sidePlaceable?.placeRelative(0, 0, zIndex = 3f)
            ripplePlaceable?.placeRelative(0, 0, zIndex = 3f)
            snackPlaceable?.let {
                it.placeRelative((width - it.width) / 2, height - snackBottomOffsetPx - it.height, zIndex = 3f)
            }
        }
    }
}

/** Title row shown while player controls are visible. */
@Composable
internal fun PlayerTopChrome(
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
internal fun PlayerBottomChrome(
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
        modifier = Modifier.layoutId(PlayerChromeSlot.BottomChrome),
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
        AuroraMinimizedProgressBar(
            viewModel = viewModel,
            durationMs = durationMs,
            modifier = Modifier.layoutId(PlayerChromeSlot.MinimizedProgress),
            onSeekBy = onSeekBy,
        )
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
internal fun PlayerTopFeedbackCluster(
    speedMultiplier: Float?,
    topOverlay: PlayerOverlay?,
    modifier: Modifier = Modifier,
) {
    val retainedSpeedRef = remember { floatArrayOf(speedMultiplier ?: 2f) }
    val retainedTopRef = remember { arrayOfNulls<PlayerOverlay>(1) }
    if (speedMultiplier != null) retainedSpeedRef[0] = speedMultiplier
    if (topOverlay != null) retainedTopRef[0] = topOverlay
    val displayedSpeed = speedMultiplier ?: retainedSpeedRef[0]
    val displayedTop = topOverlay ?: retainedTopRef[0]
    Column(
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = GlassTokens.gutter),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TopFeedbackStackGap),
    ) {
        MediaTopFeedbackAnimated(visible = speedMultiplier != null) {
            AuroraSpeedPillContent(displayedSpeed)
        }
        MediaTopFeedbackAnimated(visible = topOverlay != null) {
            displayedTop?.let { AuroraTopOverlayContent(it) }
        }
    }
}

@Composable
private fun PlayerSnackbarHost(
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = GlassTokens.gutter)
            .testTag("player_snackbar_host"),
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
    hasMinimizedProgress: Boolean = false,
) {
    val topOverlay = overlayState.overlay?.takeUnless(::isSidePlayerOverlay)
    val sideOverlay = overlayState.overlay?.takeIf(::isSidePlayerOverlay)

    PlayerTopFeedbackCluster(
        speedMultiplier = overlayState.speedMultiplier,
        topOverlay = topOverlay,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .mediaTopFeedbackOffset(controlsVisible, topBarHeightPx),
    )

    AuroraSideOverlay(sideOverlay)
    DoubleTapRipple(rippleEvent)

    val density = LocalDensity.current
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val minProgressLinePx = with(density) { AuroraTokens.AuroraMinProgressHeight.roundToPx() }
    val barGapPx = with(density) { MediaFeedbackTokens.BarGap.roundToPx() }
    val bottomOffsetPx = resolvePlayerSnackbarBottomOffsetPx(
        bottomChromeHeightPx = if (bottomChromeVisible) bottomChromeHeightPx else 0,
        hasMinimizedProgress = hasMinimizedProgress,
        navBottomPx = navBottomPx,
        minProgressLinePx = minProgressLinePx,
        barGapPx = barGapPx,
    )
    val bottomOffsetDp = with(density) { bottomOffsetPx.toDp() }
    PlayerSnackbarHost(
        snackbarHostState = snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = bottomOffsetDp),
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

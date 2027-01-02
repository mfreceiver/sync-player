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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.MediaFeedbackTokens
import cn.vectory.syncplayer.ui.components.MediaTopFeedbackAnimated
import cn.vectory.syncplayer.ui.components.TopBarAnchorHeightCache
import cn.vectory.syncplayer.ui.components.mediaTopFeedbackOffset
import cn.vectory.syncplayer.ui.glass.GlassTokens

/**
 * State-less layout of the player screen: every value is hoisted, nothing here owns state
 * or talks to the engine on its own. The composables mirror the root [Box] slots of
 * [PlayerScreen] in composition order: top chrome, bottom chrome, settings modal, feedback
 * layer, and the error overlay (always last so it intercepts touches).
 */

private val TopFeedbackStackGap = 6.dp

internal enum class PlayerChromeSlot {
    BottomChrome,
    MinimizedProgress,
    TopSpeedFeedback,
    TopTransientFeedback,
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
    sideChrome: @Composable () -> Unit = {},
) {
    val safeTopInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
    val navInsets = WindowInsets.navigationBars
    val density = LocalDensity.current
    val topBarAnchorCache = remember(density.density, density.fontScale) { TopBarAnchorHeightCache() }
    val topOverlay = overlayState.overlay?.takeUnless(::isSidePlayerOverlay)
    val sideOverlay = overlayState.overlay?.takeIf(::isSidePlayerOverlay)
    Layout(
        contents = listOf(
            topChrome,
            bottomChrome,
            settingsModal,
            { PlayerTopFeedbackSlots(overlayState.speedMultiplier, topOverlay) },
            { AuroraSideOverlay(sideOverlay) },
            { DoubleTapRipple(rippleEvent) },
            { PlayerSnackbarHost(snackbarHostState) },
            sideChrome,
        ),
        modifier = modifier.fillMaxSize(),
    ) { groups, constraints ->
        measurePlayerChrome(
            groups = groups,
            constraints = constraints,
            safeTopPx = safeTopInsets.getTop(this),
            navBottomPx = navInsets.getBottom(this),
            topBarAnchorCache = topBarAnchorCache,
        )
    }
}

private fun MeasureScope.measurePlayerChrome(
    groups: List<List<Measurable>>,
    constraints: Constraints,
    safeTopPx: Int,
    navBottomPx: Int,
    topBarAnchorCache: TopBarAnchorHeightCache,
): MeasureResult {
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val top = groups[0].firstOrNull()?.measure(loose)
    val bottom = groups[1].firstOrNull { it.layoutId == PlayerChromeSlot.BottomChrome }?.measure(loose)
    val minimized = groups[1].firstOrNull { it.layoutId == PlayerChromeSlot.MinimizedProgress }?.measure(loose)
    val settings = groups[2].firstOrNull()?.measure(constraints)
    val speed = groups[3].firstOrNull { it.layoutId == PlayerChromeSlot.TopSpeedFeedback }?.measure(loose)
    val transient = groups[3].firstOrNull { it.layoutId == PlayerChromeSlot.TopTransientFeedback }?.measure(loose)
    val side = groups[4].firstOrNull()?.measure(constraints)
    val ripple = groups[5].firstOrNull()?.measure(constraints)
    val snack = groups[6].firstOrNull()?.measure(loose)
    val sideChrome = groups.getOrNull(7)?.firstOrNull()?.measure(loose)
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val barGapPx = MediaFeedbackTokens.BarGap.roundToPx()
    val snackOffset = resolvePlayerSnackbarBottomOffsetPx(
        bottom?.height ?: 0,
        minimized != null,
        navBottomPx,
        AuroraTokens.AuroraMinProgressHeight.roundToPx(),
        barGapPx,
    )
    val bottomTop = resolveBottomOccupiedTopPx(
        PlayerBottomOccupiedInputs(
            height, navBottomPx, bottom?.height ?: 0, minimized?.height ?: 0, snack?.height ?: 0, snackOffset,
        ),
    )
    val speedH = speed?.height ?: 0
    val topBarBottomPx = top?.height ?: 0
    val rememberedTopBarPx = topBarAnchorCache.recordAndGet(topBarBottomPx, safeTopPx)
    val topPlacement = resolveTopFeedbackPlacement(
        PlayerTopFeedbackInputs(
            height, topBarBottomPx, safeTopPx, MediaFeedbackTokens.FixedTopAnchorOffset.roundToPx(),
            barGapPx, TopFeedbackStackGap.roundToPx(), bottomTop, speedH, transient?.height ?: 0, rememberedTopBarPx,
        ),
    )
    return layout(width, height) {
        top?.placeRelative(0, 0, zIndex = 1f)
        bottom?.placeRelative(0, height - bottom.height, zIndex = 1f)
        minimized?.placeRelative(0, height - minimized.height, zIndex = 1f)
        sideChrome?.let {
            val sideY = resolveSideChromeYPx(height, it.height, topBarBottomPx, bottomTop, barGapPx)
            it.place(width - it.width, sideY, zIndex = 1f)
        }
        settings?.placeRelative(0, 0, zIndex = 2f)
        var topY = topPlacement.topYPx
        if (topPlacement.showSpeed) {
            speed?.placeRelative((width - speed.width) / 2, topY, zIndex = 3f)
            topY += speedH + topPlacement.activeGapPx
        }
        if (topPlacement.showTransient) transient?.placeRelative((width - transient.width) / 2, topY, zIndex = 3f)
        side?.placeRelative(0, 0, zIndex = 3f)
        ripple?.placeRelative(0, 0, zIndex = 3f)
        snack?.placeRelative((width - snack.width) / 2, height - snackOffset - snack.height, zIndex = 3f)
    }
}

private fun resolveSideChromeYPx(
    containerHeightPx: Int,
    sideHeightPx: Int,
    topBarBottomPx: Int,
    bottomTopPx: Int,
    barGapPx: Int,
): Int {
    val minY = topBarBottomPx + barGapPx
    val maxY = (bottomTopPx - barGapPx - sideHeightPx).coerceAtLeast(minY)
    return ((containerHeightPx - sideHeightPx) / 2).coerceIn(minY, maxY)
}

/** Title row shown while player controls are visible. */
@Composable
internal fun PlayerTopChrome(
    fileName: String,
    visible: Boolean,
    onHeightChanged: (Int) -> Unit = {},
    isTrashed: Boolean = false,
    trashEnabled: Boolean = true,
    onToggleTrash: (() -> Unit)? = null,
    onExit: () -> Unit,
) {
    AuroraTopRow(
        fileName = fileName,
        visible = visible,
        onHeightChanged = onHeightChanged,
        isTrashed = isTrashed,
        trashEnabled = trashEnabled,
        onToggleTrash = onToggleTrash,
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
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onPreviousVideo: (() -> Unit)?,
    onNextVideo: (() -> Unit)?,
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
            onBack10 = onBack10,
            onForward10 = onForward10,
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

@Composable
private fun PlayerTopFeedbackSlots(
    speedMultiplier: Float?,
    topOverlay: PlayerOverlay?,
) {
    var retainedSpeed by remember { mutableFloatStateOf(speedMultiplier ?: 2f) }
    var retainedTop by remember { mutableStateOf<PlayerOverlay?>(null) }
    SideEffect {
        if (speedMultiplier != null) retainedSpeed = speedMultiplier
        if (topOverlay != null) retainedTop = topOverlay
    }
    val displayedSpeed = speedMultiplier ?: retainedSpeed
    val displayedTop = topOverlay ?: retainedTop
    val slotModifier = Modifier
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .padding(horizontal = GlassTokens.gutter)
    MediaTopFeedbackAnimated(
        visible = speedMultiplier != null,
        modifier = slotModifier.layoutId(PlayerChromeSlot.TopSpeedFeedback),
    ) {
        AuroraSpeedPillContent(displayedSpeed)
    }
    MediaTopFeedbackAnimated(
        visible = topOverlay != null,
        modifier = slotModifier.layoutId(PlayerChromeSlot.TopTransientFeedback),
    ) {
        displayedTop?.let { AuroraTopOverlayContent(it) }
    }
}

@Composable
internal fun PlayerTopFeedbackCluster(
    speedMultiplier: Float?,
    topOverlay: PlayerOverlay?,
    modifier: Modifier = Modifier,
) {
    var retainedSpeed by remember { mutableFloatStateOf(speedMultiplier ?: 2f) }
    var retainedTop by remember { mutableStateOf<PlayerOverlay?>(null) }
    SideEffect {
        if (speedMultiplier != null) retainedSpeed = speedMultiplier
        if (topOverlay != null) retainedTop = topOverlay
    }
    val displayedSpeed = speedMultiplier ?: retainedSpeed
    val displayedTop = topOverlay ?: retainedTop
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

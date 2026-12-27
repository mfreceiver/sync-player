package cn.vectory.syncplayer.player

import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.theme.MotionTokens
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.util.formatDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import java.math.BigDecimal

/** Player-private fixed art direction; it deliberately does not use dynamic theme colours. */
internal object AuroraTokens {
    val AuroraCanvas = Color(0xFF000000)
    val AuroraSurface = Color(0xFF101318)
    val AuroraSurfacePressed = Color(0xFF192330)
    val AuroraText = Color(0xFFF5F7FA)
    val AuroraTextSecondary = Color(0xFF9AA3AD)
    val AuroraBlue = Color(0xFF64B5F6)
    val AuroraPurple = Color(0xFF9575CD)
    val AuroraDestructive = Color(0xFFFF8A80)
    val AuroraPanelScrim = Color.Black.copy(alpha = 0.48f)
    val AuroraTrack = AuroraText.copy(alpha = 0.22f)
    val AuroraDisabled = AuroraTextSecondary.copy(alpha = 0.38f)
    val AuroraPanelFill = AuroraSurface
    val AuroraPillFill = AuroraSurface
    val AuroraGradient = Brush.horizontalGradient(0f to AuroraBlue, 1f to AuroraPurple)

    val AuroraEdgePadding = GlassTokens.gutter
    val AuroraTopRowHeight = 48.dp
    val AuroraTopBarGap = GlassTokens.gap
    val AuroraChromeStackGap = 8.dp
    val AuroraBottomInset = 16.dp
    val AuroraProgressTouchHeight = 48.dp
    val AuroraProgressHeight = 4.dp
    val AuroraMinProgressHeight = 1.dp
    val AuroraControlSize = 48.dp
    val AuroraPlaySize = 64.dp
    val AuroraControlGap = 16.dp
    val AuroraControlRowMaxWidth = 420.dp
    val AuroraIconSize = 24.dp
    val AuroraPlayIconSize = 30.dp
    val AuroraPillRadius = 24.dp
    val AuroraPillPaddingH = 16.dp
    val AuroraPillPaddingV = 10.dp
    val AuroraPanelRadius = GlassTokens.modalRadius
    val AuroraPanelBorder = 1.5.dp
    val AuroraPanelMaxWidth = 560.dp
    const val AuroraPanelMaxHeightFraction = 0.80f
    val AuroraSettingsRowHeight = 48.dp
    val AuroraRecycleRowHeight = 52.dp
    val AuroraFileNameSize = 15.sp
    val AuroraLabelSize = 12.sp
    val AuroraAuxSize = 13.sp
    const val FineScrubActivationDp = 12f
    const val FineScrubQuarterEnterDp = 40f
    const val FineScrubQuarterReturnDp = 32f
    const val FineScrubTenthEnterDp = 80f
    const val FineScrubTenthReturnDp = 72f
    const val FineScrubFactorFull = 1f
    const val FineScrubFactorQuarter = 0.25f
    const val FineScrubFactorTenth = 0.10f
    const val FineScrubTickRangeSeconds = 30
    val AuroraNumeralFont = FontFamily.SansSerif
    val AuroraNumeralWeight = FontWeight.SemiBold
    val AuroraNumeralStyle = TextStyle(
        fontFamily = AuroraNumeralFont,
        fontWeight = AuroraNumeralWeight,
        fontFeatureSettings = "tnum",
    )

    const val AuroraRevealStaggerMs = 40
    val AuroraControlSlideSpring: FiniteAnimationSpec<IntOffset> = spring(dampingRatio = 0.78f, stiffness = 600f)
    // Durations come from the shared MotionTokens (150/200/280ms); the curves stay Aurora's own.
    // The remaining literals (ripple, press, micro fades) are deliberately below that scale.
    val AuroraControlSlideOut: FiniteAnimationSpec<IntOffset> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraTopSlideIn: FiniteAnimationSpec<IntOffset> =
        tween(durationMillis = MotionTokens.EmphasisMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraTopSlideOut: FiniteAnimationSpec<IntOffset> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraFadeIn: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraFadeOut: FiniteAnimationSpec<Float> = tween(durationMillis = 120, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
    val AuroraOverlayAlpha: FiniteAnimationSpec<Float> = tween(durationMillis = 90, easing = LinearEasing)
    val AuroraOverlayFadeOut: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraPanelAlpha: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraPanelExpandSpring: FiniteAnimationSpec<IntSize> = spring(dampingRatio = 0.82f, stiffness = 520f)
    val AuroraPanelScaleSpring: FiniteAnimationSpec<Float> = spring(dampingRatio = 0.82f, stiffness = 520f)
    val AuroraPanelShrink: FiniteAnimationSpec<IntSize> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraIconMorph: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraIconExit: FiniteAnimationSpec<Float> = tween(durationMillis = 90, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraPillEnter: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
    val AuroraPillExit: FiniteAnimationSpec<Float> = tween(durationMillis = 110, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraRipple: FiniteAnimationSpec<Float> = tween(durationMillis = 360, easing = androidx.compose.animation.core.FastOutSlowInEasing)

    val AuroraProgressFill: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
    val AuroraPress: FiniteAnimationSpec<Float> = tween(durationMillis = 80, easing = androidx.compose.animation.core.FastOutSlowInEasing)
}

internal enum class SeekSource { NONE, PROGRESS_BAR, GESTURE }

internal data class AuroraChromeVisibility(
    val showProgressZone: Boolean,
    val showControlRow: Boolean,
    val showMinimizedProgress: Boolean,
)

internal fun resolveAuroraChromeVisibility(
    showControls: Boolean,
    seekSource: SeekSource,
): AuroraChromeVisibility {
    val showProgressZone = showControls || seekSource != SeekSource.NONE
    return AuroraChromeVisibility(
        showProgressZone = showProgressZone,
        showControlRow = showControls,
        showMinimizedProgress = !showProgressZone,
    )
}

internal fun resolveSegmentTargetMs(
    segmentStartX: Float,
    currentX: Float,
    widthPx: Int,
    durationMs: Long,
    segmentStartTargetMs: Long,
    factor: Float,
): Long {
    val safeWidth = max(widthPx, 1).toDouble()
    val safeDuration = max(durationMs, 0L)
    val raw = segmentStartTargetMs.toDouble() +
        ((currentX - segmentStartX).toDouble() / safeWidth) * safeDuration.toDouble() * factor.toDouble()
    return raw.roundToLong().coerceIn(0L, safeDuration)
}

internal fun resolveAbsoluteTrackTargetMs(x: Float, widthPx: Int, durationMs: Long): Long =
    (x.toDouble() / widthPx.coerceAtLeast(1) * durationMs.coerceAtLeast(0L))
        .roundToLong().coerceIn(0L, durationMs.coerceAtLeast(0L))

/** Track movement is always absolute, even beyond either edge. */
@Suppress("UNUSED_PARAMETER") // Preserve call compatibility without fine-seek behavior.
internal class TrackSeekResolver(
    startX: Float,
    startTargetMs: Long,
    private val widthPx: Int,
    private val durationMs: Long,
) {
    var targetMs: Long = startTargetMs
        private set
    private var moved = false

    fun move(x: Float, nextPrecision: SeekPrecision, relativeRequested: Boolean): Long {
        targetMs = resolveAbsoluteTrackTargetMs(x, widthPx, durationMs)
        moved = true
        return targetMs
    }

    fun finish(tapX: Float): Long = if (moved) targetMs else resolveAbsoluteTrackTargetMs(tapX, widthPx, durationMs)
}

@Composable
internal fun AuroraTopRow(fileName: String, visible: Boolean, onExit: () -> Unit) {
    AuroraChromeTransition(
        visible = visible,
        direction = -1,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(top = GlassTokens.gap)
                .padding(horizontal = AuroraTokens.AuroraEdgePadding)
                .height(AuroraTokens.AuroraTopRowHeight)
                .glassSurface(GlassRole.Viewer, GlassTokens.islandRadius)
                .testTag("player_top_island"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(AuroraTokens.AuroraControlSize),
                shape = CircleShape,
                color = Color.Transparent,
            ) {
                IconButton(onClick = onExit, modifier = Modifier.fillMaxSize().testTag("player_aurora_exit")) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.player_exit),
                        tint = AuroraTokens.AuroraText,
                        modifier = Modifier.size(AuroraTokens.AuroraIconSize),
                    )
                }
            }
            Spacer(Modifier.width(AuroraTokens.AuroraTopBarGap))
            Text(
                text = fileName,
                color = AuroraTokens.AuroraText,
                fontSize = AuroraTokens.AuroraFileNameSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = GlassTokens.gutter),
            )
        }
    }
}

@Composable
internal fun AuroraBottomChrome(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    AuroraChromeTransition(visible, modifier, direction = 1, content = content)
}

@Composable
private fun AuroraChromeTransition(
    visible: Boolean,
    modifier: Modifier = Modifier,
    direction: Int,
    content: @Composable () -> Unit,
) {
    val layer = rememberGraphicsLayer()
    var retainedHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(animationSpec = AuroraTokens.AuroraFadeIn) +
            slideInVertically(animationSpec = AuroraTokens.AuroraTopSlideIn, initialOffsetY = { direction * (it / 3) }),
        exit = fadeOut(animationSpec = AuroraTokens.AuroraFadeOut) +
            slideOutVertically(animationSpec = AuroraTokens.AuroraTopSlideOut, targetOffsetY = { direction * (it / 4) }),
    ) {
        // Exit draws only the last chrome layer: no buttons, semantics or pointer
        // handlers remain above the gesture view while the image fades away.
        Box(
            Modifier.fillMaxWidth()
                .then(if (visible) Modifier.onSizeChanged { retainedHeightPx = it.height }
                    else Modifier.height(with(density) { retainedHeightPx.toDp() }))
                .drawWithContent {
                    if (visible) layer.record { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                },
        ) {
            if (visible) content()
        }
    }
}

@Composable
internal fun AuroraBottomArea(
    visibility: AuroraChromeVisibility,
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    durationMs: Long,
    isPlaying: Boolean,
    onOpenSettings: () -> Unit,
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onRotate: () -> Unit,
    onPreviousVideo: (() -> Unit)? = null,
    onNextVideo: (() -> Unit)? = null,
    // Autoplay intent synchronization must be provided by the caller's togglePlay callback;
    // direct inline control of exoPlayer here is forbidden to avoid breaking switch-while-paused semantics.
    onTogglePlay: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = AuroraTokens.AuroraEdgePadding),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (visibility.showControlRow) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 400.dp) {
                    Row(
                        Modifier.align(Alignment.CenterEnd).glassSurface(GlassRole.Viewer, GlassTokens.islandRadius),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        AuroraControlButton(
                            AuroraTokens.AuroraControlSize, Icons.Filled.Settings,
                            stringResource(R.string.player_a11y_open_settings), onOpenSettings,
                            Modifier.testTag("player_aurora_open_settings"),
                        )
                        AuroraControlButton(
                            AuroraTokens.AuroraControlSize, Icons.Filled.ScreenRotation,
                            stringResource(R.string.player_a11y_rotation), onRotate,
                            Modifier.testTag("player_aurora_rotate"),
                        )
                    }
                }
            }
        }
        if (visibility.showProgressZone) {
            Column(Modifier.fillMaxWidth().glassSurface(GlassRole.Viewer, GlassTokens.cardRadius)) {
                AuroraTimeAndSpeed(viewModel, durationMs, visibility.showControlRow)
                AuroraProgressZone(viewModel, exoPlayer, durationMs)
            }
        }
        if (visibility.showProgressZone && visibility.showControlRow) {
            Spacer(Modifier.height(AuroraTokens.AuroraChromeStackGap))
        }
        if (visibility.showControlRow) {
            AuroraControlRow(
                isPlaying = isPlaying,
                onTogglePlay = onTogglePlay,
                onOpenSettings = onOpenSettings,
                onBack10 = onBack10,
                onForward10 = onForward10,
                onRotate = onRotate,
                onPreviousVideo = onPreviousVideo,
                onNextVideo = onNextVideo,
            )
        }
        if (visibility.showProgressZone || visibility.showControlRow) {
            Spacer(Modifier.height(AuroraTokens.AuroraBottomInset))
        }
    }
}

internal fun SeekPresentation.displayPosition(position: Long, safeDuration: Long): Long =
    (if (phase == SeekPhase.Dragging) targetMs else position).coerceIn(0L, safeDuration)

@Composable
private fun AuroraTimeAndSpeed(viewModel: PlayerViewModel, durationMs: Long, showControls: Boolean) {
    val position by viewModel.currentPosition.collectAsStateWithLifecycle()
    val presentation by viewModel.seekPresentation.collectAsStateWithLifecycle()
    val safeDuration = durationMs.coerceAtLeast(0L)
    val displayedPosition = presentation.displayPosition(position, safeDuration)
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Text(
                "${formatDuration(displayedPosition)} / ${formatDuration(safeDuration)}",
                color = AuroraTokens.AuroraText,
                style = MaterialTheme.typography.bodyMedium.merge(AuroraTokens.AuroraNumeralStyle),
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("player_elapsed_time"),
            )
            if (showControls) AuroraSpeedShortcut(viewModel)
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val time = children.first().measure(loose)
        val speed = children.getOrNull(1)?.measure(loose)
        val width = constraints.maxWidth
        val timeX = (width - time.width) / 2
        // Keep the timestamp on the track axis even when the shortcut needs its own row.
        val stacked = speed != null && speed.width + AuroraTokens.AuroraChromeStackGap.roundToPx() > timeX
        val speedHeight = speed?.height ?: 0
        val height = if (stacked) speedHeight + time.height else maxOf(time.height, speedHeight)
        layout(width, height) {
            time.placeRelative(timeX, if (stacked) speedHeight else (height - time.height) / 2)
            speed?.placeRelative(width - speed.width, if (stacked) 0 else (height - speed.height) / 2)
        }
    }
}

@Composable
private fun AuroraSpeedShortcut(viewModel: PlayerViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var speedMenu by remember { mutableStateOf(false) }
    Box {
        Text(
            stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(state.playbackSpeed)),
            Modifier.testTag("player_speed_shortcut").clickable { speedMenu = true }.padding(8.dp),
            color = AuroraTokens.AuroraText,
        )
        DropdownMenu(
            expanded = speedMenu, onDismissRequest = { speedMenu = false },
            containerColor = AuroraTokens.AuroraSurface,
        ) {
            listOf(1f, 1.5f, 2f).forEach { speed ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(speed)),
                            color = AuroraTokens.AuroraText,
                        )
                    },
                    onClick = { viewModel.setPlaybackSpeed(speed); speedMenu = false },
                    modifier = Modifier.testTag("player_speed_option_${formatSpeedMultiplier(speed)}"),
                )
            }
        }
    }
}

@Composable
private fun rememberControlRevealStep(): Int {
    var revealStep by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        for (step in 1..5) {
            revealStep = step
            delay(AuroraTokens.AuroraRevealStaggerMs.toLong())
        }
    }
    return revealStep
}

@Composable
internal fun AuroraControlRow(
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onRotate: () -> Unit,
    onPreviousVideo: (() -> Unit)? = null,
    onNextVideo: (() -> Unit)? = null,
) {
    val revealStep = rememberControlRevealStep()
    BoxWithConstraints(Modifier.fillMaxWidth().widthIn(max = AuroraTokens.AuroraControlRowMaxWidth)) {
        val wide = maxWidth >= 400.dp
        Row(
            modifier = Modifier.fillMaxWidth().glassSurface(GlassRole.Viewer, GlassTokens.islandRadius),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (wide) AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 4) {
                AuroraControlButton(
                    size = AuroraTokens.AuroraControlSize, icon = Icons.Filled.Settings,
                    description = stringResource(R.string.player_a11y_open_settings), onClick = onOpenSettings,
                    modifier = Modifier.testTag("player_aurora_open_settings"),
                )
            }
            if (onPreviousVideo != null) {
                AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 2) {
                    AuroraControlButton(
                        AuroraTokens.AuroraControlSize, Icons.Filled.SkipPrevious,
                        stringResource(R.string.player_a11y_prev_video), onPreviousVideo,
                    )
                }
            }
            AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 2) {
                AuroraControlButton(
                    AuroraTokens.AuroraControlSize, Icons.Filled.Replay10,
                    stringResource(R.string.player_a11y_seek_backward_10s), onBack10,
                )
            }
            AuroraControlSlot(AuroraTokens.AuroraPlaySize, revealStep >= 1) {
                AuroraPlayButton(isPlaying, onTogglePlay)
            }
            AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 3) {
                AuroraControlButton(
                    AuroraTokens.AuroraControlSize, Icons.Filled.Forward10,
                    stringResource(R.string.player_a11y_seek_forward_10s), onForward10,
                )
            }
            if (onNextVideo != null) {
                AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 3) {
                    AuroraControlButton(
                        size = AuroraTokens.AuroraControlSize, icon = Icons.Filled.SkipNext,
                        description = stringResource(R.string.player_a11y_next_video), onClick = onNextVideo,
                        modifier = Modifier.testTag("player_aurora_next_video"),
                    )
                }
            }
            if (wide) AuroraControlSlot(AuroraTokens.AuroraControlSize, revealStep >= 5) {
                AuroraControlButton(
                    AuroraTokens.AuroraControlSize, Icons.Filled.ScreenRotation,
                    stringResource(R.string.player_a11y_rotation), onRotate,
                    Modifier.testTag("player_aurora_rotate"),
                )
            }
        }
    }
}

@Composable
private fun AuroraControlSlot(size: Dp, visible: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(animationSpec = AuroraTokens.AuroraFadeIn) +
                slideInVertically(animationSpec = AuroraTokens.AuroraControlSlideSpring, initialOffsetY = { it / 3 }),
            exit = fadeOut(animationSpec = AuroraTokens.AuroraFadeOut) +
                slideOutVertically(animationSpec = AuroraTokens.AuroraControlSlideOut, targetOffsetY = { it / 4 }),
        ) {
            content()
        }
    }
}

@Composable
private fun AuroraControlButton(
    size: androidx.compose.ui.unit.Dp,
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressedScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = AuroraTokens.AuroraPress,
        label = "aurora_control_press",
    )
    Surface(
        modifier = Modifier.size(size).graphicsLayer(scaleX = pressedScale, scaleY = pressedScale),
        shape = CircleShape,
        color = Color.Transparent,
    ) {
        IconButton(
            onClick = onClick,
            modifier = Modifier.fillMaxSize().then(modifier),
            interactionSource = interactionSource,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = AuroraTokens.AuroraText,
                modifier = Modifier.size(AuroraTokens.AuroraIconSize),
            )
        }
    }
}

@Composable
private fun AuroraPlayButton(isPlaying: Boolean, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressedScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = AuroraTokens.AuroraPress,
        label = "aurora_play_press",
    )
    Surface(
        modifier = Modifier
            .size(AuroraTokens.AuroraPlaySize)
            .graphicsLayer(scaleX = pressedScale, scaleY = pressedScale)
            .background(AuroraTokens.AuroraSurfacePressed, CircleShape),
        shape = CircleShape,
        color = Color.Transparent,
    ) {
        IconButton(
        onClick = onClick, modifier = Modifier.fillMaxSize().testTag("player_aurora_play"),
        interactionSource = interactionSource,
    ) {
            AnimatedContent(
                targetState = isPlaying,
                transitionSpec = {
                    ((fadeIn(animationSpec = AuroraTokens.AuroraIconMorph) +
                        scaleIn(animationSpec = AuroraTokens.AuroraIconMorph, initialScale = 0.92f)) togetherWith
                        (fadeOut(animationSpec = AuroraTokens.AuroraIconExit) +
                            scaleOut(animationSpec = AuroraTokens.AuroraIconExit, targetScale = 0.82f)))
                        .using(SizeTransform(clip = false))
                },
                label = "aurora_play_icon",
            ) { playing ->
                Icon(
                    imageVector = if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (playing) stringResource(R.string.player_pause) else stringResource(R.string.player_play),
                    tint = AuroraTokens.AuroraText,
                    modifier = Modifier.size(AuroraTokens.AuroraPlayIconSize),
                )
            }
        }
    }
}

@Composable
internal fun AuroraProgressZone(
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    durationMs: Long,
) {
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val presentation by viewModel.seekPresentation.collectAsStateWithLifecycle()
    var trackSize by remember { mutableStateOf(IntSize.Zero) }
    val safeDuration = durationMs.coerceAtLeast(0L)
    val progressDescription = stringResource(R.string.player_a11y_fine_scrub_progress)
    val displayedPosition = presentation.displayPosition(currentPosition, safeDuration)
    val progress = if (safeDuration > 0) displayedPosition.toFloat() / safeDuration.toFloat() else 0f
    val progressStateDescription = "${formatDuration(displayedPosition)} / ${formatDuration(safeDuration)}"
    fun commitBy(delta: Long) {
        val target = (currentPosition + delta).coerceIn(0L, safeDuration)
        val session = viewModel.onProgressScrubStarted(target)
        viewModel.onProgressScrubFinished(target, session)?.let { performPresentedSeek(viewModel, exoPlayer, it) }
    }
    val actions = listOf(
        CustomAccessibilityAction(stringResource(R.string.player_a11y_seek_backward_10s)) { commitBy(-10_000L); true },
        CustomAccessibilityAction(stringResource(R.string.player_a11y_seek_forward_10s)) { commitBy(10_000L); true },
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(AuroraTokens.AuroraProgressTouchHeight)
            .testTag("player_aurora_progress_zone")
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(displayedPosition.toFloat(), 0f..safeDuration.toFloat())
                contentDescription = progressDescription
                stateDescription = progressStateDescription
                customActions = actions
            }
            .onSizeChanged { trackSize = it }
            .pointerInput(safeDuration, presentation.mediaGeneration, trackSize) {
                var session = -1L
                try {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val safeWidth = size.width.coerceAtLeast(1)
                        val playbackAnchor = viewModel.currentPosition.value.coerceIn(0L, safeDuration)
                        val resolver = TrackSeekResolver(down.position.x, playbackAnchor, safeWidth, safeDuration)
                        session = viewModel.onProgressScrubStarted(playbackAnchor)
                        val finished = drag(down.id) { change ->
                            val nextTarget = resolver.move(change.position.x, SeekPrecision.Full, relativeRequested = false)
                            viewModel.onProgressScrubChanged(nextTarget, SeekPrecision.Full.factor, false, session)
                            change.consume()
                        }
                        if (finished) {
                            viewModel.onProgressScrubFinished(resolver.finish(down.position.x), session)?.let { performPresentedSeek(viewModel, exoPlayer, it) }
                        } else {
                            viewModel.onProgressScrubCancelled(session)
                        }
                    }
                } catch (e: CancellationException) {
                    viewModel.onProgressScrubCancelled(session)
                    throw e
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxWidth().height(AuroraTokens.AuroraProgressHeight).clip(RoundedCornerShape(AuroraTokens.AuroraPillRadius)).background(AuroraTokens.AuroraTrack)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(AuroraTokens.AuroraGradient))
        }
    }
}

@Composable
internal fun AuroraMinimizedProgressBar(viewModel: PlayerViewModel, durationMs: Long, onSeekBy: (Long) -> Unit) {
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val safeDuration = durationMs.coerceAtLeast(0L)
    val clampedPosition = currentPosition.coerceIn(0L, safeDuration)
    val rawProgress = if (safeDuration > 0) clampedPosition.toFloat() / safeDuration.toFloat() else 0f
    val progress by animateFloatAsState(rawProgress, animationSpec = AuroraTokens.AuroraProgressFill, label = "aurora_min_progress")
    val progressDescription = stringResource(R.string.player_a11y_fine_scrub_progress)
    val progressStateDescription = "${formatDuration(clampedPosition)} / ${formatDuration(safeDuration)}"
    val back10Description = stringResource(R.string.player_a11y_seek_backward_10s)
    val forward10Description = stringResource(R.string.player_a11y_seek_forward_10s)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(AuroraTokens.AuroraProgressTouchHeight)
            .testTag("player_aurora_minimized_progress")
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(clampedPosition.toFloat(), 0f..safeDuration.toFloat())
                contentDescription = progressDescription
                stateDescription = progressStateDescription
                customActions = listOf(
                    CustomAccessibilityAction(back10Description) { onSeekBy(-10_000L); true },
                    CustomAccessibilityAction(forward10Description) { onSeekBy(10_000L); true },
                )
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(Modifier.fillMaxWidth().height(AuroraTokens.AuroraMinProgressHeight).background(AuroraTokens.AuroraTrack)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(AuroraTokens.AuroraGradient))
        }
    }
}

@Composable
internal fun AuroraSettingsModal(
    visible: Boolean,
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
    val session = remember(visible, videoId) { Any() }
    val currentSession by rememberUpdatedState(session)
    var trashTogglePending by remember(session) { mutableStateOf(false) }
    var errorSequenceAtStart by remember { mutableStateOf<Long?>(null) }
    val openingVideoId = remember(visible) { videoId }
    LaunchedEffect(visible, showControls, videoId) {
        if (!visible) {
            trashTogglePending = false
        } else if (!showControls || videoId == null || videoId != openingVideoId) {
            trashTogglePending = false
            onDismiss()
        }
    }
    LaunchedEffect(errorSequence, trashTogglePending) {
        if (trashTogglePending && errorSequence != null && errorSequence != errorSequenceAtStart) {
            trashTogglePending = false
        }
    }
    DisposableEffect(Unit) { onDispose { trashTogglePending = false } }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = AuroraTokens.AuroraFadeIn),
        exit = fadeOut(animationSpec = AuroraTokens.AuroraFadeOut),
    ) {
        BackHandler(enabled = visible) { onDismiss() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(AuroraTokens.AuroraPanelScrim)
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier,
                color = Color.Transparent,
            ) {
                AnimatedVisibility(
                    visible = visible,
                    enter = expandVertically(
                        expandFrom = Alignment.Bottom,
                        animationSpec = AuroraTokens.AuroraPanelExpandSpring,
                    ) + scaleIn(
                        animationSpec = AuroraTokens.AuroraPanelScaleSpring,
                        initialScale = 0.96f,
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f),
                    ) + fadeIn(animationSpec = AuroraTokens.AuroraPanelAlpha),
                    exit = shrinkVertically(animationSpec = AuroraTokens.AuroraPanelShrink) +
                        fadeOut(animationSpec = AuroraTokens.AuroraFadeOut),
                ) {
                    Surface(
                        modifier = Modifier
                            // Content-adaptive width: the panel is as wide as its widest
                            // row (max intrinsic width of the radio rows / trash row /
                            // dividers), NOT min(screen, 560dp). Order matters:
                            // width(IntrinsicSize.Max) is outside widthIn(max), so the
                            // intrinsic query itself is capped at AuroraPanelMaxWidth
                            // (and by incoming screen constraints at measure time).
                            // Rows/dividers keep fillMaxWidth — under this parent they
                            // fill the FINAL panel width instead of inflating it.
                            // verticalScroll only unbounds height, so horizontal
                            // intrinsics pass through untouched.
                            .width(IntrinsicSize.Max)
                            .widthIn(max = AuroraTokens.AuroraPanelMaxWidth)
                            .heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * AuroraTokens.AuroraPanelMaxHeightFraction)
                            .padding(horizontal = AuroraTokens.AuroraEdgePadding)
                            .clip(RoundedCornerShape(AuroraTokens.AuroraPanelRadius))
                            .testTag("player_aurora_settings_panel")
                            .clickable(onClick = {}),
                        color = AuroraTokens.AuroraPanelFill,
                        shape = RoundedCornerShape(AuroraTokens.AuroraPanelRadius),
                    ) {
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()).padding(AuroraTokens.AuroraEdgePadding),
                            verticalArrangement = Arrangement.spacedBy(AuroraTokens.AuroraTopBarGap),
                        ) {
                    Text(stringResource(R.string.player_settings_group_direction), color = AuroraTokens.AuroraTextSecondary, style = MaterialTheme.typography.labelMedium)
                    AuroraRadioItem(!isFullscreen, stringResource(R.string.player_a11y_rotation)) { onDirectionChange(false) }
                    AuroraRadioItem(isFullscreen, stringResource(R.string.player_a11y_fullscreen)) { onDirectionChange(true) }
                    HorizontalDivider(color = AuroraTokens.AuroraTrack)
                    Text(stringResource(R.string.player_settings_group_speed), color = AuroraTokens.AuroraTextSecondary, style = MaterialTheme.typography.labelMedium)
                    AuroraRadioItem(playbackSpeed == 1f, stringResource(R.string.player_speed_value_1x)) {
                        onSpeedChange(1f); onDismiss()
                    }
                    AuroraRadioItem(playbackSpeed == 1.5f, stringResource(R.string.player_speed_value_1_5x)) {
                        onSpeedChange(1.5f); onDismiss()
                    }
                    AuroraRadioItem(playbackSpeed == 2f, stringResource(R.string.player_speed_value_2x)) {
                        onSpeedChange(2f); onDismiss()
                    }
                    HorizontalDivider(color = AuroraTokens.AuroraTrack)
                    Text(
                        stringResource(R.string.player_settings_group_library),
                        color = AuroraTokens.AuroraTextSecondary,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    val restore = isTrashed
                    val label = if (restore) stringResource(R.string.player_settings_restore) else stringResource(R.string.player_settings_recycle)
                    val description = if (restore) stringResource(R.string.player_a11y_restore_action) else stringResource(R.string.player_a11y_recycle_action)
                    val color = if (restore) AuroraTokens.AuroraBlue else AuroraTokens.AuroraDestructive
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = AuroraTokens.AuroraRecycleRowHeight)
                            .testTag("player_aurora_recycle_action")
                            .semantics { role = Role.Button; contentDescription = description }
                            .clickable(enabled = videoId != null && !trashTogglePending) {
                                if (trashTogglePending || videoId == null) return@clickable
                                trashTogglePending = true
                                errorSequenceAtStart = errorSequence
                                val accepted = onToggleTrash { completedId ->
                                    onTrashSucceeded(completedId)
                                    if (currentSession === session) {
                                        trashTogglePending = false
                                        onDismiss()
                                    }
                                }
                                if (!accepted) trashTogglePending = false
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (restore) Icons.Filled.RestoreFromTrash else Icons.Filled.Delete,
                            contentDescription = null,
                            tint = color,
                            modifier = Modifier.size(AuroraTokens.AuroraIconSize),
                        )
                        Spacer(Modifier.width(AuroraTokens.AuroraTopBarGap))
                        Column {
                            Text(label, color = color, style = MaterialTheme.typography.bodyMedium)
                            if (!restore) Text(stringResource(R.string.player_settings_recycle_hint), color = AuroraTokens.AuroraTextSecondary, fontSize = AuroraTokens.AuroraLabelSize)
                        }
                    }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuroraRadioItem(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(AuroraTokens.AuroraSettingsRowHeight)
            .testTag("player_aurora_radio")
            .semantics { this.selected = selected; role = Role.RadioButton }
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (selected) Icons.Filled.MoreHoriz else Icons.Filled.Block,
            contentDescription = null,
            tint = if (selected) AuroraTokens.AuroraBlue else AuroraTokens.AuroraTextSecondary,
            modifier = Modifier.size(AuroraTokens.AuroraIconSize),
        )
        Spacer(Modifier.width(AuroraTokens.AuroraTopBarGap))
        Text(label, color = if (selected) AuroraTokens.AuroraText else AuroraTokens.AuroraTextSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun AuroraPill(overlay: PlayerOverlay?) {
    AnimatedContent(
        targetState = overlay,
        transitionSpec = {
            (fadeIn(animationSpec = AuroraTokens.AuroraOverlayAlpha) + scaleIn(animationSpec = AuroraTokens.AuroraPillEnter, initialScale = 0.86f)) togetherWith
                (fadeOut(animationSpec = AuroraTokens.AuroraOverlayFadeOut) + scaleOut(animationSpec = AuroraTokens.AuroraPillExit, targetScale = 0.96f))
        },
        contentKey = { it?.let { value -> value::class } },
        label = "aurora_pill",
    ) { current ->
        if (current == null) return@AnimatedContent Box(Modifier)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Surface(
                modifier = Modifier,
                shape = RoundedCornerShape(AuroraTokens.AuroraPillRadius),
                color = AuroraTokens.AuroraPillFill,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = AuroraTokens.AuroraPillPaddingH, vertical = AuroraTokens.AuroraPillPaddingV),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AuroraTokens.AuroraTopBarGap),
                ) {
                    Icon(
                        imageVector = auroraOverlayIcon(current),
                        contentDescription = null,
                        tint = AuroraTokens.AuroraText,
                        modifier = Modifier.size(AuroraTokens.AuroraIconSize),
                    )
                    Text(auroraOverlayText(current), color = AuroraTokens.AuroraText, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

internal fun formatSpeedMultiplier(multiplier: Float): String =
    runCatching {
        BigDecimal(multiplier.toString()).stripTrailingZeros().toPlainString()
    }.getOrDefault(multiplier.toString())

@Composable
internal fun AuroraSpeedPill(multiplier: Float) {
    Box(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(top = AuroraTokens.AuroraTopRowHeight + AuroraTokens.AuroraTopBarGap * 2),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(AuroraTokens.AuroraPillRadius),
            modifier = Modifier.testTag("player_speed_pill"),
            color = AuroraTokens.AuroraPillFill.copy(alpha = 0.6f),
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = AuroraTokens.AuroraPillPaddingH,
                    vertical = AuroraTokens.AuroraPillPaddingV,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AuroraTokens.AuroraTopBarGap),
            ) {
                Icon(
                    imageVector = Icons.Filled.FastForward,
                    contentDescription = null,
                    tint = AuroraTokens.AuroraText,
                    modifier = Modifier.size(AuroraTokens.AuroraIconSize),
                )
                Text(
                    stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(multiplier)),
                    color = AuroraTokens.AuroraText,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun auroraOverlayText(overlay: PlayerOverlay): String = when (overlay) {
    is PlayerOverlay.Seek -> "${formatDuration(overlay.positionMs)} / ${formatDuration(overlay.durationMs)}"
    is PlayerOverlay.Volume -> "${overlay.percent}%"
    is PlayerOverlay.Brightness -> "${overlay.percent}%"
    is PlayerOverlay.SpeedUp -> stringResource(R.string.player_speed_up)
    is PlayerOverlay.Previous -> stringResource(R.string.player_overlay_previous)
    is PlayerOverlay.Next -> stringResource(R.string.player_overlay_next)
    is PlayerOverlay.NoPrevious -> stringResource(R.string.player_overlay_no_previous)
    is PlayerOverlay.NoNext -> stringResource(R.string.player_overlay_no_next)
    is PlayerOverlay.TrashAction -> if (overlay.isIn) stringResource(R.string.player_overlay_trash_in) else stringResource(R.string.player_overlay_trash_out)
    is PlayerOverlay.Orientation -> if (overlay.mode == OrientationMode.FULLSCREEN) stringResource(R.string.player_overlay_orientation_fullscreen) else stringResource(R.string.player_overlay_orientation_rotation)
}

private fun auroraOverlayIcon(overlay: PlayerOverlay): ImageVector = when (overlay) {
    is PlayerOverlay.Seek -> Icons.Filled.Schedule
    is PlayerOverlay.Volume -> Icons.AutoMirrored.Filled.VolumeUp
    is PlayerOverlay.Brightness -> Icons.Filled.LightMode
    is PlayerOverlay.SpeedUp -> Icons.Filled.FastForward
    is PlayerOverlay.Previous -> Icons.Filled.SkipPrevious
    is PlayerOverlay.Next -> Icons.Filled.SkipNext
    is PlayerOverlay.NoPrevious, is PlayerOverlay.NoNext -> Icons.Filled.Block
    is PlayerOverlay.TrashAction -> if (overlay.isIn) Icons.Filled.Delete else Icons.Outlined.DeleteOutline
    is PlayerOverlay.Orientation -> if (overlay.mode == OrientationMode.FULLSCREEN) Icons.Filled.Fullscreen else Icons.Filled.ScreenRotation
}

internal data class RippleEvent(val sequence: Long, val xFraction: Float, val yFraction: Float)

@Composable
internal fun DoubleTapRipple(event: RippleEvent?) {
    if (event == null) return
    val progress = remember { Animatable(0f) }
    LaunchedEffect(event.sequence) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = AuroraTokens.AuroraRipple)
    }
    Canvas(Modifier.fillMaxSize()) {
        val center = Offset(size.width * event.xFraction, size.height * event.yFraction)
        drawCircle(
            brush = AuroraTokens.AuroraGradient,
            radius = min(size.width, size.height) * 0.32f * progress.value,
            center = center,
            alpha = 0.52f * (1f - progress.value),
            style = Stroke(width = AuroraTokens.AuroraPanelBorder.toPx()),
        )
    }
}

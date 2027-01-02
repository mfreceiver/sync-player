package cn.vectory.syncplayer.player

import cn.vectory.syncplayer.ui.components.MediaFeedbackPill
import cn.vectory.syncplayer.ui.components.MediaFeedbackTokens
import cn.vectory.syncplayer.ui.components.MediaTopFeedbackAnimated
import cn.vectory.syncplayer.ui.components.mediaTopFeedbackOffset
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings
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
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.util.formatDuration
import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import java.math.BigDecimal

/** Player-private fixed art direction; it deliberately does not use dynamic theme colours. */
internal object AuroraTokens {
    val AuroraCanvas = Color(0xFF000000)
    val AuroraSurface = Color(0xFF101318)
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
    // Card height is 104dp: 48dp progress+time row overlapped by 12dp with 64dp control row + 4dp bottom padding.
    val AuroraBottomInset = 48.dp
    val AuroraProgressTouchHeight = 48.dp
    val AuroraControlRowOverlap = 12.dp
    val AuroraControlRowBottomPadding = 4.dp
    val AuroraTrackInset = 12.dp
    val AuroraProgressHeight = 4.dp
    val AuroraMinProgressHeight = 1.dp
    val AuroraControlSize = 48.dp
    val AuroraPlaySize = 64.dp
    val AuroraControlGap = 8.dp
    val AuroraControlRowMaxWidth = 288.dp
    val AuroraNeonBorderWidth = 1.5.dp
    val AuroraNeonGlowRadius = 6.dp
    val AuroraNeonButtonGap = 12.dp
    val AuroraNeonRing = Brush.linearGradient(0f to AuroraBlue, 1f to AuroraPurple)
    val AuroraIconSize = 24.dp
    val AuroraPlayIconSize = 30.dp
    val AuroraPillRadius = 24.dp
    val AuroraPanelRadius = GlassTokens.modalRadius
    val AuroraPanelBorder = 1.5.dp
    val AuroraPanelMaxWidth = 560.dp
    const val AuroraPanelMaxHeightFraction = 0.80f
    val AuroraSettingsRowHeight = 48.dp
    val AuroraRecycleRowHeight = 52.dp
    val AuroraFileNameSize = 15.sp
    val AuroraLabelSize = 12.sp
    val AuroraAuxSize = 13.sp
    val AuroraNumeralFont = FontFamily.SansSerif
    val AuroraNumeralWeight = FontWeight.SemiBold
    val AuroraNumeralStyle = TextStyle(
        fontFamily = AuroraNumeralFont,
        fontWeight = AuroraNumeralWeight,
        fontFeatureSettings = "tnum",
    )

    val AuroraFadeIn: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.FastMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraFadeOut: FiniteAnimationSpec<Float> = tween(durationMillis = 120, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
    val AuroraPanelAlpha: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraPanelExpandSpring: FiniteAnimationSpec<IntSize> = spring(dampingRatio = 0.82f, stiffness = 520f)
    val AuroraPanelScaleSpring: FiniteAnimationSpec<Float> = spring(dampingRatio = 0.82f, stiffness = 520f)
    val AuroraPanelShrink: FiniteAnimationSpec<IntSize> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraIconMorph: FiniteAnimationSpec<Float> =
        tween(durationMillis = MotionTokens.StandardMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    val AuroraIconExit: FiniteAnimationSpec<Float> = tween(durationMillis = 90, easing = androidx.compose.animation.core.FastOutLinearInEasing)
    val AuroraRipple: FiniteAnimationSpec<Float> =
        tween(durationMillis = 260, easing = androidx.compose.animation.core.FastOutSlowInEasing)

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
    private val insetPx: Int = 0,
) {
    var targetMs: Long = startTargetMs
        private set
    private var moved = false

    fun move(x: Float, nextPrecision: SeekPrecision, relativeRequested: Boolean): Long {
        targetMs = targetAt(x)
        moved = true
        return targetMs
    }

    fun finish(tapX: Float): Long = if (moved) targetMs else targetAt(tapX)

    private fun targetAt(x: Float) = resolveAbsoluteTrackTargetMs(x - insetPx, widthPx - 2 * insetPx, durationMs)
}

@Composable
internal fun AuroraTopRow(
    fileName: String,
    visible: Boolean,
    modifier: Modifier = Modifier,
    onHeightChanged: (Int) -> Unit = {},
    isTrashed: Boolean = false,
    trashEnabled: Boolean = true,
    onToggleTrash: (() -> Unit)? = null,
    onExit: () -> Unit,
) {
    AuroraChromeTransition(
        visible = visible,
        modifier = modifier,
        onHeightChanged = onHeightChanged,
    ) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )
                .padding(top = GlassTokens.gap)
                .padding(horizontal = AuroraTokens.AuroraEdgePadding),
            content = {
                AuroraTopTitleIsland(fileName = fileName, onExit = onExit)
                if (onToggleTrash != null) {
                    AuroraTopTrashButton(
                        isTrashed = isTrashed,
                        enabled = trashEnabled,
                        onClick = onToggleTrash,
                    )
                }
            },
        ) { children, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val trash = if (children.size > 1) children[1].measure(loose) else null
            val gapPx = AuroraTokens.AuroraTopBarGap.roundToPx()
            val islandCap = (constraints.maxWidth * 0.8f).toInt()
            val islandMaxW = if (trash != null) {
                minOf(islandCap, (constraints.maxWidth - trash.width - gapPx).coerceAtLeast(0))
            } else {
                islandCap
            }
            val island = children[0].measure(loose.copy(maxWidth = islandMaxW))
            val height = maxOf(island.height, trash?.height ?: 0)
            layout(constraints.maxWidth, height) {
                island.placeRelative(0, (height - island.height) / 2)
                trash?.placeRelative(constraints.maxWidth - trash.width, (height - trash.height) / 2)
            }
        }
    }
}

@Composable
private fun AuroraTopTitleIsland(fileName: String, onExit: () -> Unit) {
    Row(
        modifier = Modifier
            .heightIn(min = AuroraTokens.AuroraTopRowHeight)
            .background(AuroraTokens.AuroraSurface.copy(alpha = 0.56f), CircleShape)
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
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.weight(1f, fill = false).padding(end = GlassTokens.gutter),
        )
    }
}

@Composable
private fun AuroraTopTrashButton(
    isTrashed: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .size(AuroraTokens.AuroraControlSize)
            .background(AuroraTokens.AuroraSurface.copy(alpha = 0.56f), CircleShape),
        shape = CircleShape,
        color = Color.Transparent,
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxSize().testTag("player_aurora_recycle_action"),
        ) {
            Icon(
                imageVector = if (isTrashed) Icons.Filled.Delete else Icons.Outlined.Delete,
                contentDescription = stringResource(
                    if (isTrashed) R.string.player_a11y_restore_action
                    else R.string.player_a11y_recycle_action,
                ),
                tint = if (isTrashed) AuroraTokens.AuroraDestructive else AuroraTokens.AuroraText,
                modifier = Modifier.size(AuroraTokens.AuroraIconSize),
            )
        }
    }
}

@Composable
internal fun AuroraBottomChrome(
    visible: Boolean,
    modifier: Modifier = Modifier,
    onHeightChanged: (Int) -> Unit = {},
    content: @Composable () -> Unit,
) {
    AuroraChromeTransition(
        visible = visible,
        modifier = modifier,
        onHeightChanged = onHeightChanged,
        content = content,
    )
}

private data class ChromeSnapshotEnv(
    val widthPx: Int,
    val windowHeightPx: Int,
    val insetLeftPx: Int,
    val insetTopPx: Int,
    val insetRightPx: Int,
    val insetBottomPx: Int,
    val navBarBottomPx: Int,
    val layoutDirection: LayoutDirection,
    val density: Float,
    val fontScale: Float,
)

private class ChromeSnapshotState {
    var env: ChromeSnapshotEnv? = null
    var widthPx: Int = 0
    var heightPx: Int = 0
    var lastReportedHeightPx: Int = 0
    var valid: Boolean = false

    fun record(
        currentEnv: ChromeSnapshotEnv,
        measuredWidthPx: Int,
        measuredHeightPx: Int,
        onHeightChanged: (Int) -> Unit,
    ) {
        if (measuredHeightPx > 0) {
            env = currentEnv
            widthPx = measuredWidthPx
            heightPx = measuredHeightPx
            valid = true
            reportHeight(measuredHeightPx, onHeightChanged)
        } else {
            invalidateAndClearReport(onHeightChanged)
        }
    }

    fun resolveExitingSize(currentEnv: ChromeSnapshotEnv, onHeightChanged: (Int) -> Unit): IntSize {
        val matches = valid && env == currentEnv && widthPx > 0 && heightPx > 0
        if (matches) return IntSize(widthPx, heightPx)
        invalidateAndClearReport(onHeightChanged)
        return IntSize.Zero
    }

    fun canDraw(drawWidthPx: Int, drawHeightPx: Int): Boolean =
        valid && widthPx > 0 && heightPx > 0 && widthPx == drawWidthPx && heightPx == drawHeightPx

    fun reset(onHeightChanged: (Int) -> Unit) {
        val shouldReportZero = lastReportedHeightPx != 0
        env = null
        widthPx = 0
        heightPx = 0
        valid = false
        lastReportedHeightPx = 0
        if (shouldReportZero) onHeightChanged(0)
    }

    private fun invalidateAndClearReport(onHeightChanged: (Int) -> Unit) {
        env = null
        widthPx = 0
        heightPx = 0
        valid = false
        reportHeight(0, onHeightChanged)
    }

    private fun reportHeight(nextHeightPx: Int, onHeightChanged: (Int) -> Unit) {
        if (lastReportedHeightPx != nextHeightPx) {
            lastReportedHeightPx = nextHeightPx
            onHeightChanged(nextHeightPx)
        }
    }
}

@Composable
private fun AuroraChromeTransition(
    visible: Boolean,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = true,
    onHeightChanged: (Int) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val layer = rememberGraphicsLayer()
    val snapshot = remember { ChromeSnapshotState() }
    val safeDrawing = WindowInsets.safeDrawing
    val navBars = WindowInsets.navigationBars
    val currentLayoutDirection = LocalLayoutDirection.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(animationSpec = AuroraTokens.AuroraFadeIn),
        exit = fadeOut(animationSpec = AuroraTokens.AuroraFadeOut),
    ) {
        DisposableEffect(Unit) {
            onDispose { snapshot.reset(onHeightChanged) }
        }
        // Exit draws only the last chrome layer: no buttons, semantics or pointer
        // handlers remain above the gesture view while the image fades away.
        Box(
            Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .layout { measurable, constraints ->
                    val currentEnv = ChromeSnapshotEnv(
                        widthPx = constraints.maxWidth,
                        windowHeightPx = constraints.maxHeight,
                        insetLeftPx = safeDrawing.getLeft(this, currentLayoutDirection),
                        insetTopPx = safeDrawing.getTop(this),
                        insetRightPx = safeDrawing.getRight(this, currentLayoutDirection),
                        insetBottomPx = safeDrawing.getBottom(this),
                        navBarBottomPx = navBars.getBottom(this),
                        layoutDirection = currentLayoutDirection,
                        density = density,
                        fontScale = fontScale,
                    )
                    if (visible) {
                        val placeable = measurable.measure(constraints)
                        snapshot.record(currentEnv, placeable.width, placeable.height, onHeightChanged)
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(0, 0)
                        }
                    } else {
                        val size = snapshot.resolveExitingSize(currentEnv, onHeightChanged)
                        layout(size.width, size.height) {}
                    }
                }
                .drawWithContent {
                    if (visible) {
                        layer.record { this@drawWithContent.drawContent() }
                        drawLayer(layer)
                    } else if (snapshot.canDraw(size.width.roundToInt(), size.height.roundToInt())) {
                        drawLayer(layer)
                    }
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
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onPreviousVideo: (() -> Unit)? = null,
    onNextVideo: (() -> Unit)? = null,
    // Autoplay intent synchronization must be provided by the caller's togglePlay callback;
    // direct inline control of exoPlayer here is forbidden to avoid breaking switch-while-paused semantics.
    onTogglePlay: () -> Unit,
) {
    val progressOnly = visibility.showProgressZone && !visibility.showControlRow
    val outerBottomPadding = AuroraTokens.AuroraBottomInset + if (progressOnly) {
        AuroraTokens.AuroraPlaySize - AuroraTokens.AuroraControlRowOverlap + AuroraTokens.AuroraControlRowBottomPadding
    } else {
        0.dp
    }
    val cardBottomPadding = if (visibility.showControlRow) AuroraTokens.AuroraControlRowBottomPadding else 0.dp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = AuroraTokens.AuroraEdgePadding)
            .padding(bottom = outerBottomPadding)
            .glassSurface(GlassRole.Viewer, GlassTokens.cardRadius)
            .padding(bottom = cardBottomPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (visibility.showProgressZone && visibility.showControlRow) {
            // Overlap unused lower touch padding of the track row and upper padding of the
            // control row so icons sit closer to the timeline without shrinking touch targets.
            Layout(
                modifier = Modifier.fillMaxWidth(),
                content = {
                    AuroraProgressAndTime(viewModel, exoPlayer, durationMs)
                    AuroraControlRow(
                        isPlaying = isPlaying,
                        onTogglePlay = onTogglePlay,
                        onBack10 = onBack10,
                        onForward10 = onForward10,
                        onPreviousVideo = onPreviousVideo,
                        onNextVideo = onNextVideo,
                    )
                },
            ) { children, constraints ->
                val progress = children[0].measure(constraints.copy(minHeight = 0))
                val controls = children[1].measure(constraints.copy(minHeight = 0))
                val overlapPx = AuroraTokens.AuroraControlRowOverlap.roundToPx()
                val controlsY = (progress.height - overlapPx).coerceAtLeast(0)
                val height = maxOf(progress.height, controlsY + controls.height)
                layout(constraints.maxWidth, height) {
                    progress.placeRelative(0, 0)
                    controls.placeRelative(0, controlsY)
                }
            }
        } else if (visibility.showProgressZone) {
            AuroraProgressAndTime(viewModel, exoPlayer, durationMs)
        } else if (visibility.showControlRow) {
            AuroraControlRow(
                isPlaying = isPlaying,
                onTogglePlay = onTogglePlay,
                onBack10 = onBack10,
                onForward10 = onForward10,
                onPreviousVideo = onPreviousVideo,
                onNextVideo = onNextVideo,
            )
        }
    }
}

internal val LocalCancelScreenGesture = staticCompositionLocalOf<() -> Unit> { {} }

private fun SeekPresentation.displayDuration(durationMs: Long): Long =
    (if (phase != SeekPhase.Idle) this.durationMs else durationMs).coerceAtLeast(0L)

internal fun SeekPresentation.displayPosition(position: Long, safeDuration: Long): Long =
    (if (phase == SeekPhase.Dragging) targetMs else position).coerceIn(0L, safeDuration)

@Composable
private fun AuroraProgressAndTime(
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    durationMs: Long,
) {
    val position by viewModel.currentPosition.collectAsStateWithLifecycle()
    val presentation by viewModel.seekPresentation.collectAsStateWithLifecycle()
    val safeDuration = presentation.displayDuration(durationMs)
    val displayedPosition = presentation.displayPosition(position, safeDuration)
    // Place current time and total duration inline at the start/end of the track row to
    // eliminate the extra vertical row while preserving AuroraProgressZone's 48dp touch height.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            formatDuration(displayedPosition),
            color = AuroraTokens.AuroraText,
            style = MaterialTheme.typography.labelMedium.merge(AuroraTokens.AuroraNumeralStyle),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .padding(start = AuroraTokens.AuroraTrackInset)
                .testTag("player_elapsed_time"),
        )
        Box(modifier = Modifier.weight(1f)) {
            AuroraProgressZone(viewModel, exoPlayer, durationMs)
        }
        Text(
            formatDuration(safeDuration),
            color = AuroraTokens.AuroraTextSecondary,
            style = MaterialTheme.typography.labelMedium.merge(AuroraTokens.AuroraNumeralStyle),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .padding(end = AuroraTokens.AuroraTrackInset)
                .testTag("player_total_duration"),
        )
    }
}

@Composable
internal fun AuroraRightFloatingActions(
    visible: Boolean,
    playbackSpeed: Float,
    speedMenu: Boolean,
    onSpeedMenu: (Boolean) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onRotate: () -> Unit,
    modifier: Modifier = Modifier,
    isFullscreen: Boolean = false,
) {
    AuroraChromeTransition(
        visible = visible,
        modifier = modifier,
        fillWidth = false,
    ) {
        Column(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Right))
                .padding(end = AuroraTokens.AuroraEdgePadding)
                .padding(AuroraTokens.AuroraNeonGlowRadius),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AuroraTokens.AuroraNeonButtonGap),
        ) {
            NeonSpeedButton(playbackSpeed, speedMenu, onSpeedMenu, onSelectSpeed)
            NeonRotateButton(isFullscreen = isFullscreen, onClick = onRotate)
        }
    }
}

@Composable
private fun NeonFloatingCircleButton(
    active: Boolean,
    testTag: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val reduceTransparency = LocalGlassSettings.current?.reduceTransparency == true
    val fillAlpha = when {
        reduceTransparency -> 1f
        active -> 0.68f
        else -> 0.56f
    }
    val border = if (active) {
        BorderStroke(AuroraTokens.AuroraNeonBorderWidth, AuroraTokens.AuroraNeonRing)
    } else {
        BorderStroke(MediaFeedbackTokens.BorderWidth, Color.White.copy(alpha = MediaFeedbackTokens.BorderAlpha))
    }
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressedScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = AuroraTokens.AuroraPress,
        label = "neon_floating_press",
    )
    Box(
        modifier = Modifier
            .size(AuroraTokens.AuroraControlSize)
            .graphicsLayer(scaleX = pressedScale, scaleY = pressedScale)
            .drawBehind {
                if (!active) return@drawBehind
                val glowRadius = size.minDimension / 2f + AuroraTokens.AuroraNeonGlowRadius.toPx()
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to AuroraTokens.AuroraBlue.copy(alpha = 0.42f),
                        0.7f to AuroraTokens.AuroraBlue.copy(alpha = 0.19f),
                        1f to Color.Transparent,
                        center = center,
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = center,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = CircleShape,
            color = AuroraTokens.AuroraSurface.copy(alpha = fillAlpha),
            border = border,
        ) {
            IconButton(
                onClick = onClick,
                modifier = Modifier.fillMaxSize().testTag(testTag),
                interactionSource = interactionSource,
                content = content,
            )
        }
    }
}

@Composable
private fun NeonSpeedButton(
    playbackSpeed: Float,
    speedMenu: Boolean,
    onSpeedMenu: (Boolean) -> Unit,
    onSelectSpeed: (Float) -> Unit,
) {
    val boosted = playbackSpeed != 1f
    Box {
        NeonFloatingCircleButton(
            active = boosted,
            testTag = "player_speed_shortcut",
            onClick = { onSpeedMenu(true) },
        ) {
            Text(
                text = stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(playbackSpeed)),
                color = if (boosted) AuroraTokens.AuroraBlue else AuroraTokens.AuroraText,
                style = MaterialTheme.typography.labelLarge.merge(AuroraTokens.AuroraNumeralStyle),
                fontSize = AuroraTokens.AuroraAuxSize,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
            )
        }
        DropdownMenu(
            expanded = speedMenu,
            onDismissRequest = { onSpeedMenu(false) },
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
                    onClick = { onSelectSpeed(speed); onSpeedMenu(false) },
                    modifier = Modifier.testTag("player_speed_option_${formatSpeedMultiplier(speed)}"),
                )
            }
        }
    }
}

@Composable
private fun NeonRotateButton(isFullscreen: Boolean, onClick: () -> Unit) {
    NeonFloatingCircleButton(
        active = isFullscreen,
        testTag = "player_aurora_rotate",
        onClick = onClick,
    ) {
        Icon(
            imageVector = Icons.Filled.ScreenRotation,
            contentDescription = stringResource(R.string.player_a11y_rotation),
            tint = if (isFullscreen) AuroraTokens.AuroraBlue else AuroraTokens.AuroraText,
            modifier = Modifier.size(AuroraTokens.AuroraIconSize),
        )
    }
}

@Composable
internal fun AuroraControlRow(
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onBack10: () -> Unit,
    onForward10: () -> Unit,
    onPreviousVideo: (() -> Unit)? = null,
    onNextVideo: (() -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val playSize = AuroraTokens.AuroraPlaySize
        val desiredSide = AuroraTokens.AuroraControlSize
        val sideCount = 4
        val maxGap = AuroraTokens.AuroraControlGap
        val fullButtonsWidth = playSize + desiredSide * sideCount
        val (size, gap) = when {
            maxWidth >= fullButtonsWidth + maxGap * sideCount -> desiredSide to maxGap
            maxWidth >= fullButtonsWidth -> desiredSide to (maxWidth - fullButtonsWidth) / sideCount
            else -> ((maxWidth - playSize) / sideCount).coerceAtLeast(0.dp) to 0.dp
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AuroraControlButton(
                size, Icons.Filled.SkipPrevious, stringResource(R.string.player_a11y_prev_video),
                onPreviousVideo, Modifier.testTag("player_aurora_previous_video"),
            )
            AuroraControlButton(
                size, Icons.Filled.Replay10, stringResource(R.string.player_a11y_seek_backward_10s), onBack10,
            )
            AuroraPlayButton(isPlaying, onTogglePlay)
            AuroraControlButton(
                size, Icons.Filled.Forward10, stringResource(R.string.player_a11y_seek_forward_10s), onForward10,
            )
            AuroraControlButton(
                size, Icons.Filled.SkipNext, stringResource(R.string.player_a11y_next_video),
                onNextVideo, Modifier.testTag("player_aurora_next_video"),
            )
        }
    }
}

@Composable
private fun AuroraControlButton(
    size: androidx.compose.ui.unit.Dp,
    icon: ImageVector,
    description: String,
    onClick: (() -> Unit)?,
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
            enabled = onClick != null,
            onClick = onClick ?: {},
            modifier = Modifier.fillMaxSize().then(modifier),
            interactionSource = interactionSource,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = if (onClick == null) AuroraTokens.AuroraDisabled else AuroraTokens.AuroraText,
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
            .graphicsLayer(scaleX = pressedScale, scaleY = pressedScale),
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
    val safeDuration = presentation.displayDuration(durationMs)
    val cancelScreenGesture = LocalCancelScreenGesture.current
    val progressDescription = stringResource(R.string.player_a11y_progress)
    val displayedPosition = presentation.displayPosition(currentPosition, safeDuration)
    val progress = if (safeDuration > 0) displayedPosition.toFloat() / safeDuration.toFloat() else 0f
    val progressStateDescription = "${formatDuration(displayedPosition)} / ${formatDuration(safeDuration)}"
    fun commitBy(delta: Long) {
        cancelScreenGesture()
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
                        cancelScreenGesture()
                        down.consume()
                        val safeWidth = size.width.coerceAtLeast(1)
                        val playbackAnchor = viewModel.currentPosition.value.coerceIn(0L, safeDuration)
                        val resolver = TrackSeekResolver(
                            down.position.x, playbackAnchor, safeWidth, safeDuration,
                            insetPx = AuroraTokens.AuroraTrackInset.roundToPx(),
                        )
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
        val dragging = presentation.phase == SeekPhase.Dragging
        Box(
            Modifier.fillMaxWidth().padding(horizontal = AuroraTokens.AuroraTrackInset)
                .height(if (dragging) 6.dp else AuroraTokens.AuroraProgressHeight)
                .drawWithContent {
                    drawContent()
                    drawCircle(
                        AuroraTokens.AuroraText, (if (dragging) 7.dp else 4.dp).toPx(),
                        Offset(size.width * progress, size.height / 2),
                    )
                }
                .testTag("player_aurora_progress_track")
                .clip(RoundedCornerShape(AuroraTokens.AuroraPillRadius))
                .background(AuroraTokens.AuroraTrack),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(AuroraTokens.AuroraGradient))
        }
    }
}

@Composable
internal fun AuroraMinimizedProgressBar(
    viewModel: PlayerViewModel,
    durationMs: Long,
    modifier: Modifier = Modifier,
    onSeekBy: (Long) -> Unit,
) {
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val seekPresentation by viewModel.seekPresentation.collectAsStateWithLifecycle()
    val safeDuration = seekPresentation.displayDuration(durationMs)
    val clampedPosition = currentPosition.coerceIn(0L, safeDuration)
    val rawProgress = if (safeDuration > 0) clampedPosition.toFloat() / safeDuration.toFloat() else 0f
    val progress by animateFloatAsState(rawProgress, animationSpec = AuroraTokens.AuroraProgressFill, label = "aurora_min_progress")
    val progressDescription = stringResource(R.string.player_a11y_progress)
    val progressStateDescription = "${formatDuration(clampedPosition)} / ${formatDuration(safeDuration)}"
    val back10Description = stringResource(R.string.player_a11y_seek_backward_10s)
    val forward10Description = stringResource(R.string.player_a11y_seek_forward_10s)
    Box(
        modifier = modifier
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
                    val windowHeight = with(LocalDensity.current) {
                        LocalWindowInfo.current.containerSize.height.toDp()
                    }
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
                            .heightIn(max = windowHeight * AuroraTokens.AuroraPanelMaxHeightFraction)
                            .padding(horizontal = AuroraTokens.AuroraEdgePadding)
                            .clip(RoundedCornerShape(AuroraTokens.AuroraPanelRadius))
                            .testTag("player_aurora_settings_panel")
                            .clickable(onClick = {}),
                        color = AuroraTokens.AuroraPanelFill,
                        shape = RoundedCornerShape(AuroraTokens.AuroraPanelRadius),
                    ) {
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()).padding(AuroraTokens.AuroraEdgePadding),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            PlayerOptions(
                                isFullscreen, playbackSpeed, onDirectionChange,
                                onSpeedChange = { onSpeedChange(it); onDismiss() },
                            )
                            HorizontalDivider(color = AuroraTokens.AuroraTrack)
                            SettingsLabel(stringResource(R.string.player_settings_group_library))
                            val restore = isTrashed
                            val label = stringResource(
                                if (restore) R.string.player_settings_restore else R.string.player_settings_recycle,
                            )
                            val description = stringResource(
                                if (restore) R.string.player_a11y_restore_action
                                else R.string.player_a11y_recycle_action,
                            )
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
                                    if (!restore) Text(
                                        stringResource(R.string.player_settings_recycle_hint),
                                        color = AuroraTokens.AuroraTextSecondary,
                                        fontSize = AuroraTokens.AuroraLabelSize,
                                    )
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
private fun SettingsLabel(label: String) {
    Text(label, color = AuroraTokens.AuroraTextSecondary, style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun PlayerOptions(
    fullscreen: Boolean,
    speed: Float,
    onDirectionChange: (Boolean) -> Unit,
    onSpeedChange: (Float) -> Unit,
) {
    SettingsLabel(stringResource(R.string.player_settings_group_direction))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        AuroraRadioItem(!fullscreen, stringResource(R.string.player_a11y_rotation)) { onDirectionChange(false) }
        AuroraRadioItem(fullscreen, stringResource(R.string.player_a11y_fullscreen)) { onDirectionChange(true) }
    }
    SettingsLabel(stringResource(R.string.player_settings_group_speed))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        listOf(1f, 1.5f, 2f).forEach { value ->
            val label = stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(value))
            AuroraRadioItem(speed == value, label) { onSpeedChange(value) }
        }
    }
}

@Composable
private fun RowScope.AuroraRadioItem(selected: Boolean, label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier.weight(1f)
            .heightIn(min = AuroraTokens.AuroraSettingsRowHeight)
            .testTag("player_aurora_radio")
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) AuroraTokens.AuroraBlue.copy(alpha = 0.24f) else Color.Transparent)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, color = if (selected) AuroraTokens.AuroraText else AuroraTokens.AuroraTextSecondary,
            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun seekDelta(deltaMs: Long): String = stringResource(
    if (deltaMs < 0) R.string.player_delta_backward else R.string.player_delta_forward,
    formatDuration(kotlin.math.abs(deltaMs)),
)

internal fun isSidePlayerOverlay(overlay: PlayerOverlay): Boolean = when (overlay) {
    is PlayerOverlay.Volume, is PlayerOverlay.Brightness -> true
    else -> false
}

@Composable
private fun SideLevel(overlay: PlayerOverlay, percent: Int) {
    val reduceTransparency = LocalGlassSettings.current?.reduceTransparency == true
    val alpha = MediaFeedbackTokens.resolveMediaFeedbackAlpha(reduceTransparency)
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier
            .testTag("player_side_level")
            .background(AuroraTokens.AuroraPillFill.copy(alpha = alpha), shape)
            .border(
                BorderStroke(
                    MediaFeedbackTokens.BorderWidth,
                    Color.White.copy(alpha = MediaFeedbackTokens.BorderAlpha),
                ),
                shape,
            )
            .padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(auroraOverlayIcon(overlay), null, tint = AuroraTokens.AuroraText)
        Box(
            Modifier.width(5.dp).height(80.dp).clip(CircleShape).background(AuroraTokens.AuroraTrack),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(percent / 100f).background(AuroraTokens.AuroraText))
        }
        Text(auroraOverlayText(overlay), color = AuroraTokens.AuroraText, style = MaterialTheme.typography.labelMedium)
    }
}

private fun isLeftSideOverlay(overlay: PlayerOverlay): Boolean = overlay is PlayerOverlay.Brightness

private fun isRightSideOverlay(overlay: PlayerOverlay): Boolean = overlay is PlayerOverlay.Volume

@Composable
internal fun AuroraTopOverlayContent(
    overlay: PlayerOverlay,
    modifier: Modifier = Modifier,
) {
    MediaFeedbackPill(
        icon = auroraOverlayIcon(overlay),
        text = auroraOverlayText(overlay),
        modifier = modifier.testTag("player_feedback_pill"),
        polite = true,
        contentColor = AuroraTokens.AuroraText,
        containerBaseColor = AuroraTokens.AuroraPillFill,
    )
}

@Composable
internal fun AuroraSpeedPillContent(
    multiplier: Float,
    modifier: Modifier = Modifier,
) {
    MediaFeedbackPill(
        icon = Icons.Filled.FastForward,
        text = stringResource(R.string.player_speed_multiplier, formatSpeedMultiplier(multiplier)),
        modifier = modifier.testTag("player_speed_pill"),
        polite = true,
        contentColor = AuroraTokens.AuroraText,
        containerBaseColor = AuroraTokens.AuroraPillFill,
    )
}

@Composable
internal fun AuroraSideOverlay(overlay: PlayerOverlay?) {
    val leftOverlay = overlay?.takeIf(::isLeftSideOverlay)
    val rightOverlay = overlay?.takeIf(::isRightSideOverlay)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Left + WindowInsetsSides.Right))
            .padding(horizontal = AuroraTokens.AuroraEdgePadding),
    ) {
        SideEdgeOverlaySlot(
            overlay = leftOverlay,
            modifier = Modifier.align(AbsoluteAlignment.CenterLeft),
        )
        SideEdgeOverlaySlot(
            overlay = rightOverlay,
            modifier = Modifier.align(AbsoluteAlignment.CenterRight),
        )
    }
}

@Composable
private fun SideEdgeOverlaySlot(
    overlay: PlayerOverlay?,
    modifier: Modifier = Modifier,
) {
    var retained by remember { mutableStateOf<PlayerOverlay?>(null) }
    val displayed = overlay ?: retained
    SideEffect {
        if (overlay != null) retained = overlay
    }
    MediaTopFeedbackAnimated(
        visible = overlay != null,
        modifier = modifier,
    ) {
        displayed?.let { current ->
            when (current) {
                is PlayerOverlay.Volume -> SideLevel(current, current.percent)
                is PlayerOverlay.Brightness -> SideLevel(current, current.percent)
                else -> MediaFeedbackPill(
                    icon = auroraOverlayIcon(current),
                    text = auroraOverlayText(current),
                    modifier = Modifier.testTag("player_feedback_pill"),
                    polite = true,
                    contentColor = AuroraTokens.AuroraText,
                    containerBaseColor = AuroraTokens.AuroraPillFill,
                )
            }
        }
    }
}

@Composable
internal fun AuroraPill(
    overlay: PlayerOverlay?,
    controlsVisible: Boolean = true,
    topBarHeightPx: Int = -1,
) {
    if (overlay != null && isSidePlayerOverlay(overlay)) {
        AuroraSideOverlay(overlay)
        return
    }
    Box(
        modifier = Modifier.fillMaxSize().mediaTopFeedbackOffset(controlsVisible, topBarHeightPx),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedContent(
            targetState = overlay,
            transitionSpec = {
                (MediaFeedbackTokens.EnterTransition togetherWith MediaFeedbackTokens.ExitTransition).using(null)
            },
            contentKey = { value -> value?.let { it::class } },
            label = "aurora_pill",
        ) { current ->
            if (current == null) Box(Modifier) else AuroraTopOverlayContent(current)
        }
    }
}

internal fun formatSpeedMultiplier(multiplier: Float): String =
    runCatching {
        BigDecimal(multiplier.toString()).stripTrailingZeros().toPlainString()
    }.getOrDefault(multiplier.toString())

@Composable
internal fun AuroraSpeedPill(
    multiplier: Float,
    controlsVisible: Boolean = true,
    topBarHeightPx: Int = -1,
) {
    Box(
        modifier = Modifier.fillMaxSize().mediaTopFeedbackOffset(controlsVisible, topBarHeightPx),
        contentAlignment = Alignment.TopCenter,
    ) {
        AuroraSpeedPillContent(multiplier)
    }
}

@Composable
private fun auroraOverlayText(overlay: PlayerOverlay): String = when (overlay) {
    is PlayerOverlay.Skip -> seekDelta(overlay.deltaMs)
    is PlayerOverlay.Volume -> stringResource(R.string.player_level_percent, overlay.percent)
    is PlayerOverlay.Brightness -> stringResource(R.string.player_level_percent, overlay.percent)
    is PlayerOverlay.Previous -> stringResource(R.string.player_overlay_previous)
    is PlayerOverlay.Next -> stringResource(R.string.player_overlay_next)
    is PlayerOverlay.NoPrevious -> stringResource(R.string.player_overlay_no_previous)
    is PlayerOverlay.NoNext -> stringResource(R.string.player_overlay_no_next)
    is PlayerOverlay.Trashed -> stringResource(R.string.player_overlay_trashed)
    is PlayerOverlay.Restored -> stringResource(R.string.player_overlay_restored)
    is PlayerOverlay.Orientation -> if (overlay.mode == OrientationMode.FULLSCREEN) {
        stringResource(R.string.player_overlay_orientation_fullscreen)
    } else {
        stringResource(R.string.player_overlay_orientation_rotation)
    }
}

private fun auroraOverlayIcon(overlay: PlayerOverlay): ImageVector = when (overlay) {
    is PlayerOverlay.Skip -> if (overlay.deltaMs < 0) Icons.Filled.Replay10 else Icons.Filled.Forward10
    is PlayerOverlay.Volume -> Icons.AutoMirrored.Filled.VolumeUp
    is PlayerOverlay.Brightness -> Icons.Filled.LightMode
    is PlayerOverlay.Previous -> Icons.Filled.SkipPrevious
    is PlayerOverlay.Next -> Icons.Filled.SkipNext
    is PlayerOverlay.NoPrevious, is PlayerOverlay.NoNext -> Icons.Filled.Block
    is PlayerOverlay.Trashed -> Icons.Filled.Delete
    is PlayerOverlay.Restored -> Icons.Filled.RestoreFromTrash
    is PlayerOverlay.Orientation -> if (overlay.mode == OrientationMode.FULLSCREEN) {
        Icons.Filled.Fullscreen
    } else {
        Icons.Filled.ScreenRotation
    }
}

internal data class RippleEvent(val sequence: Long, val xFraction: Float, val yFraction: Float)

internal const val DOUBLE_TAP_RIPPLE_PEAK_ALPHA = 0.30f
internal const val DOUBLE_TAP_RIPPLE_FRACTION = 0.14f
internal val DoubleTapRippleMaxRadius = 64.dp

internal fun resolveDoubleTapRippleRadius(widthPx: Float, heightPx: Float, maxRadiusPx: Float): Float =
    min(min(widthPx, heightPx) * DOUBLE_TAP_RIPPLE_FRACTION, maxRadiusPx).coerceAtLeast(0f)

@Composable
internal fun DoubleTapRipple(event: RippleEvent?) {
    if (event == null) return
    val progress = remember(event.sequence) { Animatable(0f) }
    var completed by remember(event.sequence) { mutableStateOf(false) }
    LaunchedEffect(event.sequence) {
        progress.animateTo(1f, animationSpec = AuroraTokens.AuroraRipple)
        completed = true
    }
    if (completed) return
    Canvas(Modifier.fillMaxSize().testTag("player_double_tap_ripple")) {
        val center = Offset(size.width * event.xFraction, size.height * event.yFraction)
        val maxRadius = resolveDoubleTapRippleRadius(size.width, size.height, DoubleTapRippleMaxRadius.toPx())
        drawCircle(
            brush = AuroraTokens.AuroraGradient,
            radius = maxRadius * progress.value,
            center = center,
            alpha = DOUBLE_TAP_RIPPLE_PEAK_ALPHA * (1f - progress.value),
            style = Stroke(width = AuroraTokens.AuroraPanelBorder.toPx()),
        )
    }
}

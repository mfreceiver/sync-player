@file:Suppress("MatchingDeclarationName")

package cn.vectory.syncplayer.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.theme.GlassViewer
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings

/** Shared visual, layout, and motion tokens for low-intrusion media feedback pills. */
object MediaFeedbackTokens {
    const val FillAlpha = 0.64f
    const val SolidAlpha = 1.0f
    const val BorderAlpha = 0.14f
    val BorderWidth: Dp = 1.dp
    val PaddingHorizontal: Dp = 14.dp
    val PaddingVertical: Dp = 8.dp
    val IconSize: Dp = 18.dp
    val ContentGap: Dp = GlassTokens.gap
    val BarGap: Dp = GlassTokens.gap
    val FallbackTopBarClearance: Dp = 48.dp + GlassTokens.gap
    val FixedTopAnchorOffset: Dp = FallbackTopBarClearance + BarGap
    const val EnterMs = 120
    const val ExitMs = 150
    const val InitialScale = 0.96f

    val EnterTransition: EnterTransition = fadeIn(tween(EnterMs)) +
        scaleIn(animationSpec = tween(EnterMs), initialScale = InitialScale)
    val ExitTransition: ExitTransition = fadeOut(tween(ExitMs))

    /** Returns opaque fill when reduced transparency is enabled, otherwise translucent fill. */
    fun resolveMediaFeedbackAlpha(reduceTransparency: Boolean): Float =
        if (reduceTransparency) SolidAlpha else FillAlpha

    /**
     * Resolves the fixed Y anchor below the top safe area for top-center feedback pills.
     *
     * Keeping the anchor at least [fixedTopOffsetPx] (and at least the tallest bar height observed
     * for the current density and font scale) prevents vertical jumping when the top bar toggles.
     */
    fun resolveTopAnchorYPx(
        topBarBottomPx: Int,
        safeTopPx: Int,
        fixedTopOffsetPx: Int,
        barGapPx: Int,
        rememberedTopBarContentHeightPx: Int = 0,
    ): Int {
        val fixedAnchorY = safeTopPx + fixedTopOffsetPx
        val rememberedAnchorY = if (rememberedTopBarContentHeightPx > 0) {
            safeTopPx + rememberedTopBarContentHeightPx + barGapPx
        } else {
            fixedAnchorY
        }
        val measuredAnchorY = if (topBarBottomPx > 0) {
            topBarBottomPx + barGapPx
        } else {
            fixedAnchorY
        }
        return maxOf(fixedAnchorY, rememberedAnchorY, measuredAnchorY)
    }

    /**
     * Computes top offset below the top safe area.
     *
     * Stays at [FixedTopAnchorOffset] when controls are hidden or at standard bar height, and
     * shifts down only when a visible measured bar exceeds the standard clearance.
     */
    fun resolveTopFeedbackOffset(
        controlsVisible: Boolean,
        topBarHeightPx: Int,
        density: Float,
    ): Dp {
        val measured = if (controlsVisible && topBarHeightPx > 0) {
            (topBarHeightPx / density.coerceAtLeast(0.01f)).dp + BarGap
        } else {
            0.dp
        }
        return maxOf(FixedTopAnchorOffset, measured)
    }
}

/**
 * Tracks the tallest measured top-bar height (excluding the top safe-area inset) for the
 * current density and font scale so hiding or showing the bar does not shift top feedback.
 */
class TopBarAnchorHeightCache {
    private var contentHeightPx: Int = 0

    fun recordAndGet(topBarBottomPx: Int, safeTopPx: Int): Int {
        if (topBarBottomPx > 0) {
            val contentPx = (topBarBottomPx - safeTopPx).coerceAtLeast(0)
            if (contentPx > contentHeightPx) contentHeightPx = contentPx
        }
        return contentHeightPx
    }
}

/** Positions top-center feedback within safe horizontal/top insets and below any visible top bar. */
@Composable
fun Modifier.mediaTopFeedbackOffset(
    controlsVisible: Boolean,
    topBarHeightPx: Int,
): Modifier {
    val density = LocalDensity.current.density
    val topOffset = MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible, topBarHeightPx, density)
    return this
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .padding(horizontal = GlassTokens.gutter)
        .padding(top = topOffset)
}

/** Animates a feedback pill in place (no scaling on a full-screen parent container). */
@Composable
fun MediaTopFeedbackAnimated(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = MediaFeedbackTokens.EnterTransition,
        exit = MediaFeedbackTokens.ExitTransition,
    ) {
        content()
    }
}

/** Unified single-line feedback pill shared by video and image viewers. */
@Composable
fun MediaFeedbackPill(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    polite: Boolean = true,
    contentColor: Color = Color.White,
    containerBaseColor: Color = GlassViewer,
) {
    val reduceTransparency = LocalGlassSettings.current?.reduceTransparency == true
    val alpha = MediaFeedbackTokens.resolveMediaFeedbackAlpha(reduceTransparency)
    val semanticsModifier = if (polite) {
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    } else {
        Modifier
    }
    Surface(
        modifier = modifier.then(semanticsModifier),
        shape = CircleShape,
        color = containerBaseColor.copy(alpha = alpha),
        border = BorderStroke(
            width = MediaFeedbackTokens.BorderWidth,
            color = Color.White.copy(alpha = MediaFeedbackTokens.BorderAlpha),
        ),
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = MediaFeedbackTokens.PaddingHorizontal,
                vertical = MediaFeedbackTokens.PaddingVertical,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MediaFeedbackTokens.ContentGap),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(MediaFeedbackTokens.IconSize),
            )
            Text(
                text = text,
                color = contentColor,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

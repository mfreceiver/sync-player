package cn.vectory.syncplayer.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.theme.GlassLightRim
import cn.vectory.syncplayer.ui.theme.GlassMint
import cn.vectory.syncplayer.ui.theme.GlassSky
import cn.vectory.syncplayer.ui.theme.GlassViewer
import cn.vectory.syncplayer.ui.theme.GlassSettings
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings

/**
 * Only chrome casts a shadow. A popup has a window/scrim already, and controls
 * inside a panel change the panel's contrast without adding another elevation.
 */
enum class GlassRole(
    internal val lightOpacity: Float,
    internal val darkOpacity: Float,
    internal val highlight: Float,
    internal val rim: Float,
    internal val elevation: Dp = 0.dp,
) {
    Card(.46f, .52f, .035f, .16f),
    Header(.50f, .58f, .035f, .20f),
    Floating(.50f, .58f, .045f, .26f, 5.dp),
    Modal(.90f, .92f, .035f, .20f),
    Message(.90f, .92f, .035f, .20f),
    Viewer(.72f, .72f, .035f, .20f),
    Media(1f, 1f, 0f, 0f),
}

/**
 * One surface owns the silhouette. [accent] is mixed into its fill, never
 * drawn as an inset overlay. Only siblings outside a source may sample it.
 */
@Composable
fun Modifier.glassSurface(
    role: GlassRole = GlassRole.Card,
    radius: Dp = 24.dp,
    source: GlassSource? = null,
    accent: Color = Color.Transparent,
): Modifier {
    val palette = MaterialTheme.colorScheme
    val solid = shouldUseSolidGlass(LocalGlassSettings.current, source)
    val dark = role == GlassRole.Viewer || palette.background.luminance() < .4f
    val tint = when (role) {
        GlassRole.Viewer -> GlassViewer
        GlassRole.Message -> palette.surfaceContainerHigh
        else -> palette.surfaceContainer
    }
    val shape = RoundedCornerShape(radius)
    val base = if (role.elevation > 0.dp && !solid) shadow(role.elevation, shape, clip = false) else this
    val clipped = base.clip(shape)
    val fill = accent.compositeOver(
        tint.copy(alpha = if (solid) 1f else if (dark) role.darkOpacity else role.lightOpacity)
    )
    if (solid || role == GlassRole.Media) return clipped.background(fill)

    val surface = if (source != null) clipped.sampleGlass(source, radius) else clipped
    return surface.drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val highlight = role.highlight
        val glint = Brush.linearGradient(listOf(Color.White.copy(alpha = highlight), Color.Transparent))
        val edge = if (dark) Color.White else GlassLightRim
        val rim = Brush.linearGradient(listOf(
            edge.copy(alpha = role.rim), edge.copy(alpha = role.rim * .28f),
            edge.copy(alpha = role.rim * .64f),
        ))
        // The same clip trims the outer half of the stroke.
        val stroke = Stroke(1.5.dp.toPx())
        onDrawWithContent {
            drawRect(fill)
            drawRect(glint)
            drawContent()
            drawOutline(outline, rim, style = stroke)
        }
    }
}

private fun shouldUseSolidGlass(settings: GlassSettings?, source: GlassSource?): Boolean =
    settings?.reduceTransparency == true || (source != null && source.layer == null)

@Composable
fun Modifier.glassCanvas(): Modifier {
    val scheme = MaterialTheme.colorScheme
    val base = scheme.background
    if (LocalGlassSettings.current?.reduceTransparency == true) return background(base)
    val dark = base.luminance() < 0.4f
    return drawWithCache {
        val r = size.maxDimension.coerceAtLeast(1f)
        val mint = Brush.radialGradient(
            listOf(lerp(GlassMint, scheme.tertiary, .18f).copy(alpha = if (dark) 0.22f else 0.20f),
            Color.Transparent), Offset(size.width * -0.10f, size.height * 0.08f), r * 0.72f)
        val sky = Brush.radialGradient(
            listOf(lerp(GlassSky, scheme.tertiary, .18f).copy(alpha = if (dark) 0.22f else 0.18f),
            Color.Transparent), Offset(size.width * 1.15f, size.height * 0.72f), r * 0.70f)
        onDrawBehind {
            drawRect(base)
            drawRect(mint)
            drawRect(sky)
        }
    }
}

package cn.vectory.syncplayer.ui.glass

import cn.vectory.syncplayer.ui.theme.LocalGlassSettings

import android.app.ActivityManager
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

class GlassSource internal constructor(internal val layer: GraphicsLayer?) {
    internal var origin by mutableStateOf(Offset.Zero)
}

@Composable
fun rememberGlassSource(): GlassSource {
    val context = LocalContext.current
    val lowRam = remember(context) { context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true }
    val enabled = LocalGlassSettings.current?.reduceTransparency != true &&
        !lowRam && LocalView.current.isHardwareAccelerated
    val layer = if (enabled) rememberGraphicsLayer() else null
    return remember(layer) { GlassSource(layer) }
}

// Record only siblings behind the controls. The sampled layer must never contain its own output.
fun Modifier.glassSource(source: GlassSource): Modifier {
    val layer = source.layer ?: return this
    return onGloballyPositioned { source.origin = it.positionInRoot() }.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

private const val LENS = """
uniform shader scene;
uniform float2 extent;
uniform float radius;
uniform float band;
half4 main(float2 p) {
    float2 center = extent * 0.5;
    float2 v = p - center;
    float2 d = abs(v) - (center - radius);
    float2 arc = max(d, float2(0.0));
    float inset = radius - length(arc) - min(max(d.x, d.y), 0.0);
    float t = 1.0 - smoothstep(0.0, band, inset);
    float2 n = sign(v) * arc / max(length(arc), 0.001);
    return scene.eval(clamp(p - n * (band * 0.48 * t), float2(0.0), extent));
}
"""

@Composable
internal fun Modifier.sampleGlass(source: GlassSource, radius: Dp): Modifier {
    val original = source.layer ?: return this
    val sample = rememberGraphicsLayer()
    var origin by remember { mutableStateOf(Offset.Zero) }
    val lens = remember { runCatching { RuntimeShader(LENS) }.getOrNull() }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawWithCache {
        val blur = RenderEffect.createBlurEffect(10.dp.toPx(), 10.dp.toPx(), Shader.TileMode.CLAMP)
        sample.renderEffect = runCatching {
            if (lens == null) blur else {
                lens.setFloatUniform("extent", size.width, size.height)
                lens.setFloatUniform("radius", minOf(radius.toPx(), size.minDimension / 2))
                lens.setFloatUniform("band", 14.dp.toPx())
                RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(lens, "scene"), blur)
            }
        }.getOrDefault(blur).asComposeRenderEffect()
        onDrawWithContent {
            val offset = source.origin - origin
            sample.record { translate(offset.x, offset.y) { drawLayer(original) } }
            drawLayer(sample)
            drawContent()
        }
    }
}

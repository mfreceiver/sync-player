package cn.vectory.syncplayer.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import cn.vectory.syncplayer.sync.SyncPreviewActions
import cn.vectory.syncplayer.sync.SyncPreviewState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.theme.GlassSettings
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class GlassRenderingTest {
    @get:Rule val rule = createComposeRule()

    @Test fun previewActionHasNoBrightBandOnAUniformBackdrop() {
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                GlassScaffold(topBar = {}, bottomBar = {
                    SyncPreviewActions(SyncPreviewState.Idle, {}, {}, {}, {})
                }) {
                    Box(Modifier.fillMaxSize().background(Color.Black))
                }
            }
        }
        val pixels = rule.onNode(hasClickAction()).captureToImage().toPixelMap()
        // Sample inside the rim, clear of the centered icon and label.
        val x = pixels.width / 6
        assertTrue(distance(pixels[x, pixels.height / 5], pixels[x, pixels.height / 2]) < .12f)
    }

    @Test fun sampledSurfaceRespondsToBackdropAndReducedTransparencyDoesNot() {
        val changed = mutableStateOf(false)
        val dark = mutableStateOf(false)
        lateinit var settings: GlassSettings
        var samplingAvailable = false
        var originalReduced = false
        rule.setContent {
            val context = LocalContext.current
            settings = androidx.compose.runtime.remember { GlassSettings(context) }
            CompositionLocalProvider(LocalGlassSettings provides settings) {
                MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                    val source = rememberGlassSource()
                    samplingAvailable = source.layer != null
                    Box(Modifier.size(200.dp)) {
                        Box(Modifier.fillMaxSize().glassSource(source).background(
                            Brush.horizontalGradient(if (changed.value) listOf(Color.Blue, Color.Cyan)
                            else listOf(Color.Red, Color.Yellow)),
                        ))
                        Box(Modifier.padding(GlassTokens.gutter).size(120.dp)
                            .testTag("surface").glassSurface(GlassRole.Floating, GlassTokens.islandRadius, source))
                    }
                }
            }
        }
        try {
            rule.runOnIdle { originalReduced = settings.reduceTransparency; settings.reduceTransparency = false }
            rule.waitForIdle()
            assumeTrue("Hardware sampling unavailable", samplingAvailable)
            for (isDark in listOf(false, true)) {
                rule.runOnIdle { dark.value = isDark; changed.value = false }
                val before = centerPixel()
                rule.runOnIdle { changed.value = true }
                val after = centerPixel()
                assertTrue("sample must reflect the changing backdrop", distance(before, after) > .05f)
                rule.runOnIdle { settings.reduceTransparency = true; changed.value = false }
                val solidBefore = centerPixel()
                rule.runOnIdle { changed.value = true }
                val solidAfter = centerPixel()
                assertTrue("reduced transparency must hide the backdrop", distance(solidBefore, solidAfter) < .02f)
                rule.runOnIdle { settings.reduceTransparency = false }
            }
        } finally {
            rule.runOnIdle { settings.reduceTransparency = originalReduced }
        }
    }

    private fun centerPixel(): Color {
        val pixels = rule.onNodeWithTag("surface").captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 2]
    }

    private fun distance(a: Color, b: Color): Float =
        kotlin.math.abs(a.red - b.red) + kotlin.math.abs(a.green - b.green) + kotlin.math.abs(a.blue - b.blue)
}

package cn.vectory.syncplayer.ui.glass

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.theme.GlassSettings
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.sqrt

class GlassBlurTest {
    @get:Rule val rule = createComposeRule()

    @Test fun sampledStripesHaveLessLocalContrastThanUnblurredGlass() {
        val dark = mutableStateOf(false)
        lateinit var settings: GlassSettings
        var originalReduced = false
        var samplingAvailable = false
        rule.setContent {
            val context = LocalContext.current
            settings = remember { GlassSettings(context) }
            CompositionLocalProvider(LocalGlassSettings provides settings) {
                MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                    val source = rememberGlassSource()
                    samplingAvailable = source.layer != null
                    Box(Modifier.size(width = 200.dp, height = 320.dp)) {
                        Box(Modifier.fillMaxSize().glassSource(source).drawBehind {
                            val stripe = 4.dp.toPx()
                            var x = 0f
                            var light = false
                            while (x < size.width) {
                                drawRect(
                                    color = if (light) Color.White else Color.Black,
                                    topLeft = Offset(x, 0f),
                                    size = Size(stripe, size.height),
                                )
                                x += stripe
                                light = !light
                            }
                        })
                        Box(Modifier.offset(x = 20.dp, y = 20.dp).size(160.dp, 120.dp)
                            .testTag("blurred").glassSurface(GlassRole.Card, 20.dp, source))
                        // Same production tint and highlight, but no sampling or blur.
                        Box(Modifier.offset(x = 20.dp, y = 170.dp).size(160.dp, 120.dp)
                            .testTag("unblurred").glassSurface(GlassRole.Card, 20.dp))
                    }
                }
            }
        }
        try {
            rule.runOnIdle { originalReduced = settings.reduceTransparency; settings.reduceTransparency = false }
            rule.waitForIdle()
            assumeTrue("Hardware sampling unavailable", samplingAvailable)
            for (isDark in listOf(false, true)) {
                rule.runOnIdle { dark.value = isDark }
                val reference = localContrast("unblurred")
                val blurred = localContrast("blurred")
                assertTrue("Unblurred stripes must have measurable contrast: $reference", reference > .08f)
                assertTrue("Blur must suppress stripe contrast: blurred=$blurred, reference=$reference",
                    blurred < reference * .55f)
            }
        } finally {
            rule.runOnIdle { settings.reduceTransparency = originalReduced }
        }
    }

    private fun localContrast(tag: String): Float {
        val pixels = rule.onNodeWithTag(tag).captureToImage().toPixelMap()
        val y = pixels.height / 2
        val values = (pixels.width / 4 until pixels.width * 3 / 4).map { x ->
            val color = pixels[x, y]
            (color.red + color.green + color.blue) / 3f
        }
        val mean = values.average()
        return sqrt(values.map { (it - mean) * (it - mean) }.average()).toFloat()
    }
}

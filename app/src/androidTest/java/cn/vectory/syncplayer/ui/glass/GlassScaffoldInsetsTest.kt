package cn.vectory.syncplayer.ui.glass

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cn.vectory.syncplayer.ui.theme.GlassSettings
import cn.vectory.syncplayer.ui.theme.LocalGlassSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

class GlassScaffoldInsetsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun partialDragHoldsUntilReleaseThenReturnsToRest() {
        rule.setContent {
            val scope = rememberCoroutineScope()
            val header = remember { GlassHeaderScroll(scope) }
            GlassScaffold(
                headerScroll = header,
                modifier = Modifier.nestedScroll(header),
                topBar = { Box(Modifier.fillMaxWidth().height(56.dp).testTag("topBar")) },
            ) { padding ->
                LazyColumn(Modifier.fillMaxSize().testTag("list"), contentPadding = padding) {
                    items(50) { Box(Modifier.fillMaxWidth().height(64.dp)) }
                }
            }
        }
        fun bottom() = rule.onNodeWithTag("topBar").fetchSemanticsNode().boundsInRoot.bottom
        val start = bottom()
        val list = rule.onNodeWithTag("list")
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, -viewConfiguration.touchSlop - 36f))
        }
        rule.mainClock.advanceTimeBy(400)
        assertEquals(start - 36f, bottom(), 2f)
        list.performTouchInput {
            move(delayMillis = 400)
            up()
        }
        rule.waitForIdle()
        assertEquals(start, bottom(), 2f)
    }

    @Test fun topBarRespectsSystemInsetsAndOuterSpacingInBothTransparencyModes() {
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        lateinit var settings: GlassSettings
        var originalReduced = false
        rule.setContent {
            val context = LocalContext.current
            settings = remember { GlassSettings(context) }
            CompositionLocalProvider(LocalGlassSettings provides settings) {
                MaterialTheme {
                    GlassScaffold(topBar = {
                        Box(Modifier.fillMaxWidth().height(56.dp).testTag("topBar"))
                    }) { }
                }
            }
        }
        try {
            rule.runOnIdle { originalReduced = settings.reduceTransparency }
            for (reduced in listOf(false, true)) {
                rule.runOnIdle { settings.reduceTransparency = reduced }
                rule.waitForIdle()
                val bounds = rule.onNodeWithTag("topBar").fetchSemanticsNode().boundsInWindow
                val decor = rule.activity.window.decorView
                val rootInsets = ViewCompat.getRootWindowInsets(decor)
                assertNotNull("Window insets must be available", rootInsets)
                val insets = rootInsets!!.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
                )
                val navigation = rootInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
                val density = rule.activity.resources.displayMetrics.density
                val gap = GlassTokens.gap.value * density
                val gutter = GlassTokens.gutter.value * density
                assertEquals(insets.top + gap, bounds.top, 2f)
                assertEquals(maxOf(insets.left, navigation.left) + gutter, bounds.left, 2f)
                assertEquals(decor.width - maxOf(insets.right, navigation.right) - gutter, bounds.right, 2f)
            }
        } finally {
            rule.runOnIdle { settings.reduceTransparency = originalReduced }
        }
    }
}

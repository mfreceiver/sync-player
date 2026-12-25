package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import cn.vectory.syncplayer.NoOpTestApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = NoOpTestApp::class, qualifiers = "w800dp-h1280dp")
class ImageTopBarLayoutTest {
    @get:Rule val composeRule = createComposeRule()

    private var sharing by mutableStateOf(false)
    private var fontScale by mutableStateOf(1f)

    private fun setContent() {
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, fontScale)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ImageTopBar(
                            filename = "photo.jpg",
                            isTrashed = false,
                            onClose = {},
                            onShare = {},
                            sharing = sharing,
                            onCancelShare = {},
                            onTrashToggle = {},
                        )
                    }
                }
            }
        }
    }

    @Test fun shareBusyStateKeepsTheTitleSlotWidth() {
        setContent()
        val idle = composeRule.onNodeWithTag("image_top_title").fetchSemanticsNode().size.width
        composeRule.runOnIdle { sharing = true }
        composeRule.waitForIdle()
        val busy = composeRule.onNodeWithTag("image_top_title").fetchSemanticsNode().size.width
        assertEquals("sharing must not shift the title", idle, busy)
    }

    @Test fun islandGrowsWithLargeFontInsteadOfClippingTheTitle() {
        setContent()
        composeRule.runOnIdle { fontScale = 4f }
        composeRule.waitForIdle()
        val height = composeRule.onNodeWithTag("image_top_island").fetchSemanticsNode().size.height
        assertTrue("island must exceed the 48dp minimum at 4x font scale", height > 48 * composeRule.density.density)
    }
}

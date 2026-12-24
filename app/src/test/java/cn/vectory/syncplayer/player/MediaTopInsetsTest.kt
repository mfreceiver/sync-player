package cn.vectory.syncplayer.player

import android.graphics.Rect
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.WindowInsetsCompat
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.imageviewer.ImageTopBar
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = NoOpTestApp::class, qualifiers = "w800dp-h1280dp")
class MediaTopInsetsTest {
    @get:Rule val composeRule = createComposeRule()

    private fun dispatchInsets(top: Int, left: Int, status: Int) {
        composeRule.runOnIdle {
            val cutout = DisplayCutoutCompat(Rect(left, top, 0, 0), emptyList())
            val insets = WindowInsetsCompat.Builder()
                .setDisplayCutout(cutout)
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, status, 0, 0))
                .build().toWindowInsets()!!
            val content = (composeRule as AndroidComposeTestRule<*, *>).activity
                .findViewById<View>(android.R.id.content)
            content.dispatchApplyWindowInsets(insets)
        }
        composeRule.waitForIdle()
    }

    private fun assertSafe(tag: String, top: Int, left: Int) {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        val gap = 8 * composeRule.density.density
        assertTrue(
            "top island must clear the inset and gap: ${node.positionInRoot.y}",
            node.positionInRoot.y >= top + gap - 1,
        )
        assertTrue("island must clear horizontal inset", node.positionInRoot.x >= left + gap - 1)
    }

    @Test fun topControlsClearCutoutAndTransientStatusBar() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    ImageTopBar("image", false, {}, {}, false, {}, {})
                    AuroraTopRow("video", true) {}
                }
            }
        }
        dispatchInsets(top = 128, left = 48, status = 0)
        assertSafe("image_top_island", 128, 48)
        assertSafe("player_top_island", 128, 48)
        dispatchInsets(top = 128, left = 48, status = 160)
        assertSafe("image_top_island", 160, 48)
        assertSafe("player_top_island", 160, 48)
    }
}

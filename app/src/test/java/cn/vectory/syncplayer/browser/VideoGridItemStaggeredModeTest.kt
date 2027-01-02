package cn.vectory.syncplayer.browser

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import cn.vectory.syncplayer.NoOpTestApp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class VideoGridItemStaggeredModeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `staggered mode hides visible file name while keeping content description`() {
        val staggered = mutableStateOf(false)
        val fileName = "sample_image.jpg"
        composeRule.setContent {
            MaterialTheme {
                VideoGridItem(
                    videoItemId = null,
                    fileName = fileName,
                    duration = null,
                    width = 800,
                    height = 1200,
                    playbackPosition = 0L,
                    playbackDuration = 0L,
                    isCompleted = false,
                    isTrashed = false,
                    isVideo = false,
                    isImage = true,
                    staggeredMode = staggered.value,
                    onClick = {},
                    onLongClick = {},
                )
            }
        }
        composeRule.onNodeWithText(fileName).assertExists()
        composeRule.onNodeWithContentDescription(fileName).assertExists()

        composeRule.runOnIdle { staggered.value = true }
        composeRule.onNodeWithText(fileName).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(fileName).assertExists()
    }
}

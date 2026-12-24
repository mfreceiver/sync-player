package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.BrowseItem
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowserContentInsetsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun listWithBarInsetsKeepsFirstAndLastFolderReachable() {
        var opened = ""
        val folders = (0..30).map { BrowseItem(null, "Folder $it", "Folder $it", true) }
        compose.setContent {
            MaterialTheme {
                BrowserContent(
                    viewMode = BrowserViewModel.ViewMode.LIST,
                    browseItems = folders,
                    folder = "",
                    browseItemsFolder = "",
                    gridColumns = 3,
                    contentPadding = PaddingValues(top = 72.dp, bottom = 80.dp),
                    onFolderClick = { opened = it },
                    onFolderLongClick = {}, onFileOpenVideo = {}, onFileOpenImage = {},
                    onCannotPlay = {}, onFileLongClick = {},
                    onSaveScrollPosition = { _, _, _ -> }, onGetScrollPosition = { null },
                )
            }
        }
        compose.onNodeWithText("Folder 0").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("Folder 0", opened) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Folder 30"))
        compose.onNodeWithText("Folder 30").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("Folder 30", opened) }
    }
}

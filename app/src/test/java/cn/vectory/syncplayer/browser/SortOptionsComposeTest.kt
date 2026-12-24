package cn.vectory.syncplayer.browser

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.NoOpTestApp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SortOptionsComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun optionsExposeSelectionAndMinimumTouchSize() {
        compose.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    SortFieldChip(selected = true, ascending = true, mainIcon = Icons.Default.Schedule,
                        onClick = {}, modifier = Modifier.testTag("sort"), contentDescription = "sort")
                    GridColumnChip(selected = false, onClick = {}, label = "2", modifier = Modifier.testTag("columns"))
                }
            }
        }
        compose.onNodeWithTag("sort").assertIsSelected().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("columns").assertIsNotSelected().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }
}

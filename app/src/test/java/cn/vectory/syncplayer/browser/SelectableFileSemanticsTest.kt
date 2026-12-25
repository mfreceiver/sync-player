package cn.vectory.syncplayer.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.BrowseItem
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row announces its selected state to accessibility services only while selecting. */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SelectableFileSemanticsTest {
    @get:Rule val composeRule = createComposeRule()

    private val notSelecting = SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)

    @Test fun selectedStateIsAnnouncedOnlyWhileSelecting() {
        val selection = FileSelectionUi().apply { visible = listOf(7L) }
        val item = BrowseItem(7L, "sample.mp4", "sample.mp4", false)
        composeRule.setContent {
            MaterialTheme {
                SelectableFile(item, {}, state = selection) { longPress, _, modifier ->
                    Box(
                        Modifier.size(100.dp).then(modifier).testTag("row")
                            .combinedClickable(onClick = {}, onLongClick = longPress)
                    )
                }
            }
        }
        composeRule.onNodeWithTag("row").assert(notSelecting)

        composeRule.runOnIdle { selection.start() }
        composeRule.onNodeWithTag("row")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))

        composeRule.runOnIdle { selection.toggle(7L) }
        composeRule.onNodeWithTag("row")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))

        composeRule.runOnIdle { selection.clear() }
        composeRule.onNodeWithTag("row").assert(notSelecting)
    }

    @Test fun selectionNeverShrinksTheRowInGridMode() {
        val selection = FileSelectionUi().apply { visible = listOf(7L); start() }
        val item = BrowseItem(7L, "sample.mp4", "sample.mp4", false)
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.size(120.dp)) {
                    SelectableFile(item, {}, grid = true, state = selection) { longPress, _, modifier ->
                        Box(
                            Modifier.size(100.dp).then(modifier).testTag("cell")
                                .combinedClickable(onClick = {}, onLongClick = longPress)
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("cell").assertWidthIsAtLeast(100.dp)
        composeRule.runOnIdle { selection.toggle(7L) }
        composeRule.onNodeWithTag("cell").assertWidthIsAtLeast(100.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
    }
}

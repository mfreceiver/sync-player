package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BrowserTopBarLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowBarLeavesRoomForTitle() {
        compose.setContent { MaterialTheme { Box(Modifier.width(288.dp)) { Bar() } } }
        val bounds = compose.onAllNodesWithText("Folder ".repeat(30))[0].fetchSemanticsNode().boundsInRoot
        assertTrue(
            "title must have usable space",
            bounds.width >= with(compose.density) { 48.dp.toPx() },
        )
    }

    @Composable private fun Bar() {
        BrowserTopBar(
            folder = "Folder ".repeat(30), currentRelationId = 1,
            starFilterActive = false, onSelect = {}, onSettings = {}, onHome = {},
            onTitleClick = {}, onPathClick = {}, onSync = {}, onSearch = {},
            onSortFilterClick = {}, sortFilterDropdown = {},
        )
    }
}

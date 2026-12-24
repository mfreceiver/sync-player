package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseGridPaddingTest {
    @Test fun addsGridSpacingToEachScaffoldInsetInBothDirections() {
        val insets = PaddingValues(start = 4.dp, top = 60.dp, end = 8.dp, bottom = 72.dp)
        for (direction in LayoutDirection.entries) {
            val padding = browseGridPadding(insets, direction)
            assertEquals(insets.calculateStartPadding(direction) + 12.dp, padding.calculateStartPadding(direction))
            assertEquals(insets.calculateEndPadding(direction) + 12.dp, padding.calculateEndPadding(direction))
            assertEquals(72.dp, padding.calculateTopPadding())
            assertEquals(84.dp, padding.calculateBottomPadding())
        }
    }
}

package cn.vectory.syncplayer.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsContentPaddingTest {
    @Test
    fun preservesAsymmetricInsetsAndAddsVerticalSpacingInBothDirections() {
        val insets = PaddingValues(start = 128.dp, top = 24.dp, end = 12.dp, bottom = 20.dp)
        for (direction in LayoutDirection.entries) {
            val actual = settingsContentPadding(insets, direction, extraTop = 16.dp, extraBottom = 88.dp)
            assertEquals(128.dp, actual.calculateStartPadding(direction))
            assertEquals(12.dp, actual.calculateEndPadding(direction))
            assertEquals(40.dp, actual.calculateTopPadding())
            assertEquals(108.dp, actual.calculateBottomPadding())
        }
    }
}

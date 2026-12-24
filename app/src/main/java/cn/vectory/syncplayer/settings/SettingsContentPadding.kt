package cn.vectory.syncplayer.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal fun settingsContentPadding(
    padding: PaddingValues,
    direction: LayoutDirection,
    extraTop: Dp = 0.dp,
    extraBottom: Dp = 0.dp,
): PaddingValues = PaddingValues(
    start = padding.calculateStartPadding(direction),
    end = padding.calculateEndPadding(direction),
    top = padding.calculateTopPadding() + extraTop,
    bottom = padding.calculateBottomPadding() + extraBottom,
)

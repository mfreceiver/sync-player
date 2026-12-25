package cn.vectory.syncplayer.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.theme.MotionTokens

/** Tag of the lightweight refresh line shown under the top island while a retained list refreshes. */
internal const val BROWSE_REFRESH_INDICATOR_TAG = "browse_refresh_indicator"

/**
 * Thin refresh line pinned right below the top island. Drawn on top of rows that are kept on
 * screen while the next snapshot for the current folder is still loading, so the list never
 * flashes to a centered spinner. It takes no layout height and never intercepts touches.
 */
@Composable
internal fun BrowseRefreshIndicator(
    visible: Boolean,
    topPadding: Dp,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxSize(),
        enter = fadeIn(tween(MotionTokens.StandardMs)),
        exit = fadeOut(tween(MotionTokens.StandardMs)),
    ) {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topPadding)
                .height(3.dp)
                .testTag(BROWSE_REFRESH_INDICATOR_TAG),
        )
    }
}

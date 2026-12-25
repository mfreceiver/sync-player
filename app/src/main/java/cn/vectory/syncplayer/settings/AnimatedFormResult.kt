package cn.vectory.syncplayer.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import cn.vectory.syncplayer.ui.theme.MotionTokens

@Composable
internal fun <T : Any> AnimatedFormResult(value: T?, content: @Composable (T) -> Unit) {
    AnimatedContent(
        targetState = value,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        transitionSpec = {
            val spec = tween<Float>(MotionTokens.FastMs, easing = MotionTokens.StandardEasing)
            fadeIn(spec) togetherWith fadeOut(spec)
        },
        label = "form result",
    ) { result ->
        if (result != null) androidx.compose.foundation.layout.Column { content(result) }
    }
}

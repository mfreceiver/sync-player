package cn.vectory.syncplayer.ui.theme

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing

/**
 * Shared motion durations and curves so transitions, chrome reveals, and indicator fades
 * stay visually coherent and respect the system animator duration scale automatically.
 */
object MotionTokens {
    const val FastMs = 150
    const val StandardMs = 200
    const val EmphasisMs = 280
    const val ScrollbarHoldMs = 800L
    const val ScrollbarFadeMs = 300
    val StandardEasing: Easing = FastOutSlowInEasing
}

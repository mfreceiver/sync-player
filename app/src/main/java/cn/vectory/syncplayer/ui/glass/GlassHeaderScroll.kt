package cn.vectory.syncplayer.ui.glass

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Observe the list's actual movement, including its fling, without consuming any of it. */
class GlassHeaderScroll(private val scope: CoroutineScope) : NestedScrollConnection {
    internal var travel = 0f
    internal var offset by mutableFloatStateOf(0f)
        private set
    private var settling: Job? = null

    fun show() {
        settling?.cancel()
        offset = 0f
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (available.y > 0.5f) {
            show()
        } else if (consumed.y != 0f) {
            settling?.cancel()
            offset = (offset + consumed.y).coerceIn(-travel, 0f)
        }
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (offset < 0f && offset > -travel) {
            settling?.cancel()
            val target = if (-offset > travel / 2f) -travel else 0f
            settling = scope.launch {
                animate(offset, target, animationSpec = spring()) { value, _ -> offset = value }
            }
        }
        return Velocity.Zero
    }
}

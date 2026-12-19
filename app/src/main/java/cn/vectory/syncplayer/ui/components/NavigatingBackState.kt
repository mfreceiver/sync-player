package cn.vectory.syncplayer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * 「正在返回」一次性守卫。
 *
 * 返回键在导航转场期间可能被连点两次，第二次会多弹出一层目的地。首次调用先置位
 * [isNavigatingBack] 再执行 block，之后的调用一律丢弃，直到该组合离开。
 *
 * 只做去重，不含任何页面逻辑：页面自己的收尾（取消扫描 / 分析等）与导航回调
 * 都由页面写进传给 [navigateBack] 的 lambda。
 */
@Stable
class NavigatingBackState {
    var isNavigatingBack: Boolean by mutableStateOf(false)
        private set

    /** 仅首次调用执行 [block]；置位发生在执行之前。 */
    fun navigateBack(block: () -> Unit) {
        if (isNavigatingBack) return
        isNavigatingBack = true
        block()
    }
}

@Composable
fun rememberNavigatingBackState(): NavigatingBackState = remember { NavigatingBackState() }

package cn.vectory.syncplayer.ui.gesture

internal data class GesturePolicy(
    val touchSlopPx: Float,
    val doubleTapSlopPx: Float,
    val doubleTapMinMs: Long,
    val doubleTapTimeoutMs: Long,
    val longPressTimeoutMs: Long?,
    val axisRatio: Float = 1.25f,
    val observationSlopFactor: Float = 2f,
    val horizontalOnTie: Boolean = true,
)

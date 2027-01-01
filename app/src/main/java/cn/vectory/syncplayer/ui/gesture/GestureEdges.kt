package cn.vectory.syncplayer.ui.gesture

internal fun classifyEdge(x: Float, width: Float, leftInset: Float, rightInset: Float): Edge {
    if (!width.isFinite() || width <= 0f || !x.isFinite()) return Edge.None
    val left = if (!leftInset.isFinite()) 0f else leftInset.coerceAtLeast(0f)
    val right = if (!rightInset.isFinite()) 0f else rightInset.coerceAtLeast(0f)
    val inLeft = x <= left
    val inRight = x >= width - right
    return when {
        inLeft && inRight -> if (x <= width - x) Edge.Left else Edge.Right
        inLeft -> Edge.Left
        inRight -> Edge.Right
        else -> Edge.None
    }
}

@file:Suppress("MatchingDeclarationName")

package cn.vectory.syncplayer.imageviewer

import kotlin.math.max

internal object ViewerGestureFeedback {
    const val EdgeDragResistance = 0.35f
    const val PullScaleShrink = 0.25f
    const val PullAlphaFade = 0.6f
    const val DismissHeightFraction = 0.2f
}

internal fun dismissDistance(viewportHeight: Float, minimum: Float): Float =
    max(minimum, viewportHeight * ViewerGestureFeedback.DismissHeightFraction)

internal fun isDoubleTap(first: GesturePoint, second: GesturePoint, maxDistance: Float): Boolean =
    first.distanceTo(second) <= maxDistance

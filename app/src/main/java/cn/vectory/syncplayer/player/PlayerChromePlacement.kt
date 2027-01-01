package cn.vectory.syncplayer.player

internal data class PlayerBottomOccupiedInputs(
    val heightPx: Int,
    val navBottomPx: Int,
    val bottomChromeHeightPx: Int,
    val minimizedHeightPx: Int,
    val snackHeightPx: Int,
    val snackBottomOffsetPx: Int,
)

internal data class PlayerTopFeedbackInputs(
    val heightPx: Int,
    val topBarBottomPx: Int,
    val safeTopPx: Int,
    val compactTopMarginPx: Int,
    val barGapPx: Int,
    val stackGapPx: Int,
    val bottomOccupiedTopPx: Int,
    val speedHeightPx: Int,
    val transientHeightPx: Int,
)

internal data class PlayerTopFeedbackPlacement(
    val topYPx: Int,
    val showSpeed: Boolean,
    val showTransient: Boolean,
    val activeGapPx: Int,
)

internal fun resolvePlayerSnackbarBottomOffsetPx(
    bottomChromeHeightPx: Int,
    hasMinimizedProgress: Boolean,
    navBottomPx: Int,
    minProgressLinePx: Int,
    barGapPx: Int,
): Int {
    val clearancePx = when {
        bottomChromeHeightPx > 0 -> maxOf(bottomChromeHeightPx, navBottomPx)
        hasMinimizedProgress -> maxOf(minProgressLinePx, navBottomPx)
        else -> navBottomPx
    }
    return clearancePx + barGapPx
}

internal fun resolveBottomOccupiedTopPx(inputs: PlayerBottomOccupiedInputs): Int {
    var topPx = (inputs.heightPx - inputs.navBottomPx).coerceAtLeast(0)
    if (inputs.bottomChromeHeightPx > 0) {
        topPx = minOf(topPx, (inputs.heightPx - inputs.bottomChromeHeightPx).coerceAtLeast(0))
    }
    if (inputs.minimizedHeightPx > 0) {
        topPx = minOf(topPx, (inputs.heightPx - inputs.minimizedHeightPx).coerceAtLeast(0))
    }
    if (inputs.snackHeightPx > 0) {
        topPx = minOf(topPx, (inputs.heightPx - inputs.snackBottomOffsetPx - inputs.snackHeightPx).coerceAtLeast(0))
    }
    return topPx
}

internal fun shouldPlaceTopTransientPill(
    speedHeightPx: Int,
    transientHeightPx: Int,
    gapPx: Int,
    availableHeightPx: Int,
): Boolean {
    if (transientHeightPx <= 0) return false
    if (speedHeightPx <= 0) return transientHeightPx <= availableHeightPx
    return speedHeightPx + gapPx + transientHeightPx <= availableHeightPx
}

internal fun resolveTopFeedbackPlacement(inputs: PlayerTopFeedbackInputs): PlayerTopFeedbackPlacement {
    val topAnchorY = if (inputs.topBarBottomPx > 0) {
        inputs.topBarBottomPx + inputs.barGapPx
    } else {
        inputs.safeTopPx + inputs.compactTopMarginPx
    }
    val bottomClearBound = (inputs.bottomOccupiedTopPx - inputs.barGapPx).coerceAtLeast(0)
    val bottomLimit = minOf(inputs.heightPx / 2, bottomClearBound)
    val availableHeight = (bottomLimit - topAnchorY).coerceAtLeast(0)
    val hasSpeed = inputs.speedHeightPx > 0
    val showSpeed = hasSpeed && inputs.speedHeightPx <= availableHeight
    val transientFits = shouldPlaceTopTransientPill(
        speedHeightPx = inputs.speedHeightPx,
        transientHeightPx = inputs.transientHeightPx,
        gapPx = inputs.stackGapPx,
        availableHeightPx = availableHeight,
    )
    val showTransient = transientFits && (!hasSpeed || showSpeed)
    val activeGap = if (showSpeed && showTransient) inputs.stackGapPx else 0
    return PlayerTopFeedbackPlacement(topAnchorY, showSpeed, showTransient, activeGap)
}

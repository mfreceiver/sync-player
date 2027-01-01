package cn.vectory.syncplayer.player

import cn.vectory.syncplayer.ui.gesture.Edge
import cn.vectory.syncplayer.ui.gesture.PointPx

internal enum class PlayerTapZone { Previous, Next, CenterTop, CenterBottom }

internal sealed interface PlayerGesturePhase {
    data object Idle : PlayerGesturePhase
    data object Pending : PlayerGesturePhase
    data class EdgePending(val edge: Edge) : PlayerGesturePhase
    data object EdgeBackCommitted : PlayerGesturePhase
    data class Seeking(
        val baseMs: Long,
        val durationMs: Long,
        val widthPx: Int,
        val startX: Float,
        val lastX: Float,
        val targetMs: Long,
    ) : PlayerGesturePhase
    data object Brightness : PlayerGesturePhase
    data object Volume : PlayerGesturePhase
    data object Boosting : PlayerGesturePhase
    data object SuppressedUntilUp : PlayerGesturePhase
}

internal data class PlayerGestureState(
    val phase: PlayerGesturePhase = PlayerGesturePhase.Idle,
    val startPoint: PointPx = PointPx(0f, 0f),
    val lastPoint: PointPx = PointPx(0f, 0f),
)

internal data class PlayerGestureContext(
    val widthPx: Int,
    val heightPx: Int,
    val edge: Edge,
    val edgeThresholdPx: Float,
    val positionMs: Long,
    val durationMs: Long,
    val enabled: Boolean,
    val boostMultiplier: Float = 2.0f,
)

internal sealed interface PlayerGestureAction {
    data object Click : PlayerGestureAction
    data class DoubleTap(val zone: PlayerTapZone, val xFraction: Float, val yFraction: Float) : PlayerGestureAction
    data class SeekStarted(val anchorMs: Long, val durationMs: Long) : PlayerGestureAction
    data class SeekPreview(val targetMs: Long, val durationMs: Long) : PlayerGestureAction
    data class SeekCommit(val offsetMs: Long, val baseMs: Long) : PlayerGestureAction
    data object SeekCancel : PlayerGestureAction
    data object VolumeStart : PlayerGestureAction
    data class VolumeChange(val totalDelta: Float) : PlayerGestureAction
    data class BrightnessChange(val delta: Float) : PlayerGestureAction
    data class BoostStart(val multiplier: Float) : PlayerGestureAction
    data object BoostEnd : PlayerGestureAction
    data object EdgeBack : PlayerGestureAction
}

internal data class PlayerGestureResult(
    val state: PlayerGestureState,
    val actions: List<PlayerGestureAction>,
)

private const val HALF = 0.5f
private const val QUARTER = 0.25f
private const val THREE_QUARTERS = 0.75f

internal fun playerDoubleTap(point: PointPx, context: PlayerGestureContext): PlayerGestureAction.DoubleTap {
    val x = if (context.widthPx <= 0) HALF else (point.x / context.widthPx).coerceIn(0f, 1f)
    val y = if (context.heightPx <= 0) HALF else (point.y / context.heightPx).coerceIn(0f, 1f)
    val zone = when {
        x < QUARTER -> PlayerTapZone.Previous
        x > THREE_QUARTERS -> PlayerTapZone.Next
        y < HALF -> PlayerTapZone.CenterTop
        else -> PlayerTapZone.CenterBottom
    }
    return PlayerGestureAction.DoubleTap(zone, x, y)
}

internal fun playerTap(state: PlayerGestureState, action: PlayerGestureAction): PlayerGestureResult =
    if (state.phase is PlayerGesturePhase.EdgeBackCommitted) {
        PlayerGestureResult(state, emptyList())
    } else {
        PlayerGestureResult(state, listOf(action))
    }

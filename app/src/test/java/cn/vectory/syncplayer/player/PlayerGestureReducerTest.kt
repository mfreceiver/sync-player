package cn.vectory.syncplayer.player

import cn.vectory.syncplayer.ui.gesture.Axis
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.Edge
import cn.vectory.syncplayer.ui.gesture.GestureSignal
import cn.vectory.syncplayer.ui.gesture.PointPx
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerGestureReducerTest {
    private val context = PlayerGestureContext(1000, 1000, Edge.None, 50f, 10_000L, 100_000L, true)
    private var state = PlayerGestureState()

    private fun send(event: GestureSignal, current: PlayerGestureContext = context): List<PlayerGestureAction> {
        val result = reducePlayerGesture(state, event, current)
        state = result.state
        return result.actions
    }

    private fun press(x: Float = 400f, y: Float = 500f, current: PlayerGestureContext = context) {
        send(GestureSignal.Press(PointPx(x, y)), current)
    }

    private fun start(axis: Axis, x: Float, y: Float, current: PlayerGestureContext = context) =
        send(GestureSignal.DragStart(axis, state.startPoint, PointPx(x, y), PointPx(40f, 0f)), current)

    private fun move(x: Float, y: Float, current: PlayerGestureContext = context) =
        send(GestureSignal.Drag(PointPx(x, y), PointPx(0f, 0f)), current)

    @Test fun seekFreezesLockFrameAndCommitBase() {
        press()
        assertEquals(listOf(PlayerGestureAction.SeekStarted(10_000L, 100_000L)), start(Axis.Horizontal, 440f, 500f))
        assertEquals(listOf(PlayerGestureAction.SeekPreview(12_000L, 100_000L)), move(460f, 500f))
        val end = GestureSignal.DragEnd(VelocityPx(0f, 0f))
        assertEquals(listOf(PlayerGestureAction.SeekCommit(2_000L, 10_000L)), send(end, context.copy(positionMs = 90L)))
    }

    @Test fun cancellationAndDisableCancelSeekOnce() {
        press()
        start(Axis.Horizontal, 440f, 500f)
        assertEquals(listOf(PlayerGestureAction.SeekCancel), send(GestureSignal.Cancelled(CancelReason.Platform)))
        assertTrue(send(GestureSignal.Cancelled(CancelReason.Platform)).isEmpty())
        press()
        start(Axis.Horizontal, 440f, 500f)
        assertEquals(listOf(PlayerGestureAction.SeekCancel), move(450f, 500f, context.copy(enabled = false)))
        assertTrue(move(460f, 500f).isEmpty())
        send(GestureSignal.AllUp)
        assertEquals(PlayerGesturePhase.Idle, state.phase)
    }

    @Test fun durationZeroSuppressesSeek() {
        val current = context.copy(durationMs = 0L)
        press(current = current)
        assertTrue(start(Axis.Horizontal, 440f, 500f, current).isEmpty())
        assertEquals(PlayerGesturePhase.SuppressedUntilUp, state.phase)
        assertTrue(move(460f, 500f, current).isEmpty())
    }

    @Test fun edgeCommitsOnceAndOutwardSuppresses() {
        val left = context.copy(edge = Edge.Left)
        press(0f, 500f, left)
        assertTrue(start(Axis.Horizontal, 30f, 500f, left).isEmpty())
        assertEquals(listOf(PlayerGestureAction.EdgeBack), move(50f, 500f, left))
        assertTrue(move(100f, 500f, left).isEmpty())
        assertTrue(send(GestureSignal.Cancelled(CancelReason.Platform), left).isEmpty())
        press(0f, 500f, left)
        assertTrue(start(Axis.Horizontal, -60f, 500f, left).isEmpty())
        assertEquals(PlayerGesturePhase.SuppressedUntilUp, state.phase)
        send(GestureSignal.AllUp)
        val right = context.copy(edge = Edge.Right)
        press(1000f, 500f, right)
        assertEquals(listOf(PlayerGestureAction.EdgeBack), start(Axis.Horizontal, 950f, 500f, right))
    }

    @Test fun verticalEdgeReleasesToBrightnessAndRightControlsVolume() {
        val left = context.copy(edge = Edge.Left)
        press(0f, 500f, left)
        assertEquals(listOf(PlayerGestureAction.BrightnessChange(0.02f)), start(Axis.Vertical, 0f, 480f, left))
        assertEquals(listOf(PlayerGestureAction.BrightnessChange(0.03f)), move(0f, 450f, left))
        send(GestureSignal.AllUp)
        press(900f, 500f)
        assertEquals(
            listOf(PlayerGestureAction.VolumeStart, PlayerGestureAction.VolumeChange(0.02f)),
            start(Axis.Vertical, 900f, 480f),
        )
        assertEquals(listOf(PlayerGestureAction.VolumeChange(0.05f)), move(900f, 450f))
    }

    @Test fun edgeCanReleaseAfterHorizontalLock() {
        val left = context.copy(edge = Edge.Left)
        press(0f, 500f, left)
        assertTrue(start(Axis.Horizontal, 20f, 500f, left).isEmpty())
        val event = GestureSignal.Drag(PointPx(25f, 470f), PointPx(5f, -30f))
        val result = reducePlayerGesture(state, event, left, verticalThresholdPx = 10f)
        assertEquals(listOf(PlayerGestureAction.BrightnessChange(0.03f)), result.actions)
        assertEquals(PlayerGesturePhase.Brightness, result.state.phase)
    }

    @Test fun holdCannotStartFromIdle() {
        assertTrue(send(GestureSignal.HoldStart(PointPx(400f, 500f))).isEmpty())
        assertEquals(PlayerGesturePhase.Idle, state.phase)
    }

    @Test fun multiEndsBoostAndSuppressesUntilAllUp() {
        press()
        assertEquals(listOf(PlayerGestureAction.BoostStart(2f)), send(GestureSignal.HoldStart(PointPx(400f, 500f))))
        assertEquals(listOf(PlayerGestureAction.BoostEnd), send(GestureSignal.Multi(emptyList())))
        assertTrue(send(GestureSignal.HoldEnd).isEmpty())
        assertTrue(send(GestureSignal.Cancelled(CancelReason.Platform)).isEmpty())
        assertTrue(send(GestureSignal.DoubleTap(PointPx(0f, 0f))).isEmpty())
        send(GestureSignal.AllUp)
        assertEquals(listOf(PlayerGestureAction.Click), send(GestureSignal.SingleTap(PointPx(0f, 0f))))
    }

    @Test fun multiCancelsSeekAndEdgeCannotBoost() {
        press()
        start(Axis.Horizontal, 440f, 500f)
        assertEquals(listOf(PlayerGestureAction.SeekCancel), send(GestureSignal.Multi(emptyList())))
        assertTrue(send(GestureSignal.Multi(emptyList())).isEmpty())
        send(GestureSignal.AllUp)
        val left = context.copy(edge = Edge.Left)
        press(0f, 500f, left)
        assertTrue(send(GestureSignal.HoldStart(PointPx(0f, 500f)), left).isEmpty())
    }

    @Test fun edgeDominanceAndCommittedTapsAreSuppressed() {
        val left = context.copy(edge = Edge.Left)
        press(0f, 500f, left)
        assertTrue(start(Axis.Horizontal, 60f, 550f, left).isEmpty())
        assertEquals(listOf(PlayerGestureAction.EdgeBack), move(100f, 550f, left))
        assertTrue(send(GestureSignal.SingleTap(PointPx(0f, 0f)), left).isEmpty())
        assertTrue(send(GestureSignal.DoubleTap(PointPx(0f, 0f)), left).isEmpty())
        assertTrue(send(GestureSignal.DragEnd(VelocityPx(0f, 0f)), left).isEmpty())
    }

    @Test fun holdEndAndCancellationEndBoostOnce() {
        press()
        send(GestureSignal.HoldStart(PointPx(400f, 500f)))
        assertEquals(listOf(PlayerGestureAction.BoostEnd), send(GestureSignal.HoldEnd))
        assertTrue(send(GestureSignal.HoldEnd).isEmpty())
        press()
        send(GestureSignal.HoldStart(PointPx(400f, 500f)))
        assertEquals(listOf(PlayerGestureAction.BoostEnd), send(GestureSignal.Cancelled(CancelReason.Platform)))
        assertTrue(send(GestureSignal.HoldEnd).isEmpty())
    }

    @Test fun doubleTapZonesAndClamping() {
        fun zone(x: Float, y: Float) =
            send(GestureSignal.DoubleTap(PointPx(x, y))).single() as PlayerGestureAction.DoubleTap
        assertEquals(PlayerTapZone.Previous, zone(-1f, 0f).zone)
        assertEquals(0f, zone(-1f, 0f).xFraction)
        assertEquals(PlayerTapZone.Next, zone(1001f, 0f).zone)
        assertEquals(1f, zone(1001f, 0f).xFraction)
        assertEquals(PlayerTapZone.CenterTop, zone(250f, 499f).zone)
        assertEquals(PlayerTapZone.CenterBottom, zone(750f, 500f).zone)
        val zero = send(GestureSignal.DoubleTap(PointPx(20f, 30f)), context.copy(widthPx = 0, heightPx = 0)).single()
        assertEquals(PlayerGestureAction.DoubleTap(PlayerTapZone.CenterBottom, 0.5f, 0.5f), zero)
    }
}

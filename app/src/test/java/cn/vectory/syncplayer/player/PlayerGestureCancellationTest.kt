package cn.vectory.syncplayer.player

import android.content.Context
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.ui.gesture.CancelReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerGestureCancellationTest {
    private class TestView(context: Context) : GesturePlayerView(context) {
        fun detach() = onDetachedFromWindow()
    }

    private class Capture : GesturePlayerView.GestureListener {
        var cancelled = 0
        var committed = 0
        var doubleTaps = 0
        override fun onSeekCancelled() { cancelled++ }
        override fun onSeekTo(offsetMs: Long, basePositionMs: Long) { committed++ }
        override fun onSpeedUpChanged(speedUp: Boolean) = Unit
        override fun onVolumeGestureStart() = Unit
        override fun onVolumeChanged(totalDelta: Float) = Unit
        override fun onBrightnessChanged(delta: Float) = Unit
        override fun onDoubleTap(zone: GesturePlayerView.DoubleTapZone, xFraction: Float, yFraction: Float) {
            doubleTaps++
        }
    }

    private fun view(capture: Capture) = TestView(ApplicationProvider.getApplicationContext()).apply {
        layout(0, 0, 1000, 500)
        videoDuration = 100_000L
        currentPosition = 10_000L
        gestureListener = capture
    }

    private fun touch(view: TestView, time: Long, action: Int, x: Float) {
        val event = MotionEvent.obtain(0L, time, action, x, 400f, 0)
        try { view.onTouchEvent(event) } finally { event.recycle() }
    }

    private fun startSeek(view: TestView) {
        touch(view, 0L, MotionEvent.ACTION_DOWN, 400f)
        touch(view, 20L, MotionEvent.ACTION_MOVE, 440f)
    }

    @Test fun explicitCancelAndFocusLossCancelWithoutCommit() {
        val capture = Capture()
        val view = view(capture)
        startSeek(view)
        assertEquals(100_000L, view.frozenSeekDurationMs ?: -1L)
        view.cancelActiveGesture(CancelReason.MediaChanged)
        touch(view, 30L, MotionEvent.ACTION_UP, 460f)
        startSeek(view)
        view.onWindowFocusChanged(false)
        touch(view, 30L, MotionEvent.ACTION_UP, 460f)
        assertEquals(2, capture.cancelled)
        assertEquals(0, capture.committed)
        assertFalse(view.isGestureSeeking)
    }

    @Test fun detachCancelsSeek() {
        val capture = Capture()
        val view = view(capture)
        startSeek(view)
        view.detach()
        assertEquals(1, capture.cancelled)
        assertEquals(0, capture.committed)
    }

    @Test fun secondFingerCancelsSeek() {
        val capture = Capture()
        val view = view(capture)
        startSeek(view)
        val properties = Array(2) { MotionEvent.PointerProperties().apply { id = it } }
        val coords = Array(2) { MotionEvent.PointerCoords().apply { x = 440f + it * 100; y = 400f } }
        val event = MotionEvent.obtain(0L, 30L, MotionEvent.ACTION_POINTER_DOWN or
            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try { view.onTouchEvent(event) } finally { event.recycle() }
        touch(view, 40L, MotionEvent.ACTION_UP, 460f)
        assertEquals(1, capture.cancelled)
        assertEquals(0, capture.committed)
    }

    @Test fun secondTapBecomingDragDoesNotDoubleTap() {
        val capture = Capture()
        val view = view(capture)
        touch(view, 0L, MotionEvent.ACTION_DOWN, 500f)
        touch(view, 10L, MotionEvent.ACTION_UP, 500f)
        touch(view, 70L, MotionEvent.ACTION_DOWN, 500f)
        touch(view, 90L, MotionEvent.ACTION_MOVE, 550f)
        touch(view, 110L, MotionEvent.ACTION_UP, 570f)
        assertEquals(0, capture.doubleTaps)
        assertEquals(1, capture.committed)
    }
}

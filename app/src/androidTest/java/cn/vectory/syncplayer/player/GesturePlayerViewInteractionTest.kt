package cn.vectory.syncplayer.player

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GesturePlayerViewInteractionTest {
    private class Capture : GesturePlayerView.GestureListener {
        var cancelled = 0
        var committed = 0
        val speeds = mutableListOf<Boolean>()
        var doubleTap: Triple<GesturePlayerView.DoubleTapZone, Float, Float>? = null
        override fun onSeekCancelled() { cancelled++ }
        override fun onSeekTo(offsetMs: Long, basePositionMs: Long) { committed++ }
        override fun onSpeedUpChanged(speedUp: Boolean) { speeds.add(speedUp) }
        override fun onVolumeGestureStart() = Unit
        override fun onVolumeChanged(totalDelta: Float) = Unit
        override fun onBrightnessChanged(delta: Float) = Unit
        override fun onDoubleTap(zone: GesturePlayerView.DoubleTapZone, xFraction: Float, yFraction: Float) {
            doubleTap = Triple(zone, xFraction, yFraction)
        }
    }

    @Test fun secondPointerAndPlatformCancelNeverCommit() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val capture = Capture()
            val view = GesturePlayerView(ApplicationProvider.getApplicationContext<Context>()).apply {
                layout(0, 0, 1000, 500)
                videoDuration = 100_000L
                currentPosition = 10_000L
                gestureListener = capture
            }
            val now = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float) {
                val event = MotionEvent.obtain(now, now, action, x, 250f, 0)
                try { view.onTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 400f)
            send(MotionEvent.ACTION_MOVE, 440f)
            val properties = Array(2) { MotionEvent.PointerProperties().apply { id = it } }
            val coords = Array(2) { MotionEvent.PointerCoords().apply { x = 440f + it * 100; y = 250f } }
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_POINTER_DOWN or
                (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
            send(MotionEvent.ACTION_UP, 460f)
            send(MotionEvent.ACTION_DOWN, 400f)
            send(MotionEvent.ACTION_MOVE, 440f)
            send(MotionEvent.ACTION_CANCEL, 460f)
            assertEquals(2, capture.cancelled)
            assertEquals(0, capture.committed)
        }
    }

    @Test fun doubleTapUsesFirstDownForZoneAndRipple() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val capture = Capture()
            val view = GesturePlayerView(ApplicationProvider.getApplicationContext<Context>()).apply {
                layout(0, 0, 1000, 500)
                gestureListener = capture
            }
            val now = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float, time: Long) {
                val event = MotionEvent.obtain(now, time, action, x, 240f, 0)
                try { view.onTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 249f, now)
            send(MotionEvent.ACTION_UP, 249f, now + 10L)
            send(MotionEvent.ACTION_DOWN, 251f, now + 80L)
            send(MotionEvent.ACTION_UP, 251f, now + 90L)
            assertEquals(Triple(GesturePlayerView.DoubleTapZone.PREVIOUS, 0.249f, 0.48f), capture.doubleTap)
        }
    }

    @Test fun longPressReleaseRestoresSpeed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val capture = Capture()
        lateinit var view: GesturePlayerView
        var down = 0L
        instrumentation.runOnMainSync {
            view = GesturePlayerView(ApplicationProvider.getApplicationContext<Context>()).apply {
                layout(0, 0, 1000, 500)
                gestureListener = capture
            }
            down = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 500f, 250f, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        Thread.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100L)
        instrumentation.runOnMainSync {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 500f, 250f, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
            assertEquals(listOf(true, false), capture.speeds)
        }
    }
}

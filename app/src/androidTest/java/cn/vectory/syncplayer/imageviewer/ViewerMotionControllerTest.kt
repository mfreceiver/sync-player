package cn.vectory.syncplayer.imageviewer

import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.junit4.createComposeRule
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerMotionControllerTest {
    @get:Rule val rule = createComposeRule()
    private lateinit var controller: ViewerMotionController
    private var completions = 0
    private val transition = PageTransition(1, ImageSlotKey(1, 1), ImageSlotKey(2, 1), 1, PageDirection.Next)

    private fun setContent() {
        rule.setContent {
            controller = rememberViewerMotionController(GestureSize(400f, 800f)) { completions++ }
        }
        rule.mainClock.autoAdvance = false
    }

    @Test fun takeoverDuringReturnPreservesPosition() {
        setContent()
        rule.runOnIdle {
            controller.apply(ViewerTransform(rawPageX = 120f, pullY = 80f))
            controller.returnToCenter()
        }
        rule.mainClock.advanceTimeBy(100)
        rule.runOnIdle {
            val before = controller.snapshot()
            assertTrue(before.rawPageX > 0f && before.rawPageX < 120f)
            assertEquals(before, controller.takeOver().transform)
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertTrue(controller.snapshot().rawPageX > 0f) }
    }

    @Test fun takeoverInterruptsZoomAndGlide() {
        setContent()
        rule.runOnIdle { controller.zoomTo(ZoomPanState(3f, 80f, 40f)) }
        rule.mainClock.advanceTimeBy(100)
        rule.runOnIdle {
            val before = controller.snapshot()
            assertTrue(before.zoom.scale > 1f && before.zoom.scale < 3f)
            assertEquals(before, controller.takeOver().transform)
            controller.glide(VelocityPx(3000f, 2000f), PanBounds(500f, 500f))
        }
        rule.mainClock.advanceTimeBy(32)
        rule.runOnIdle { assertTrue(controller.takeOver().wasGliding) }
    }

    @Test fun turnCompletesOnceAndInterruptedTurnDoesNotComplete() {
        setContent()
        rule.runOnIdle { controller.turn(transition) }
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle { assertEquals(transition, controller.takeOver().interruptedTurn) }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertEquals(0, completions)
            controller.turn(transition)
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertEquals(1, completions) }
    }

    @Test fun cancelClearsTransientStateAndSuppressesCompletion() {
        setContent()
        val zoom = ZoomPanState(2f, 30f, 40f)
        rule.runOnIdle {
            controller.apply(ViewerTransform(zoom, rawPageX = 50f, pullY = 20f))
            controller.turn(transition)
        }
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle {
            controller.cancel(CancelReason.Platform)
            assertEquals(ViewerTransform(zoom), controller.snapshot())
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertEquals(0, completions) }
    }

    @Test fun disabledAnimationStillCompletesTurn() {
        val scale = object : MotionDurationScale {
            override val scaleFactor: Float = 0f
        }
        rule.setContent {
            val scope = rememberCoroutineScope { scale }
            val decay = rememberSplineBasedDecay<Float>()
            controller = remember(scope, decay) {
                DefaultViewerMotionController(scope, decay, { GestureSize(400f, 800f) }) { completions++ }
            }
        }
        rule.runOnIdle { controller.turn(transition) }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, completions) }
    }
}

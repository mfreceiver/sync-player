package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerPointerCancellationTest {
    @get:Rule val rule = createComposeRule()
    private val actions = mutableListOf<ViewerAction>()
    private val motion = PointerTestMotion()
    private var visible by mutableStateOf(true)
    private var geometry by mutableStateOf(
        GestureGeometry(GestureSize(400f, 400f), GestureSize(400f, 400f)),
    )

    private fun setContent() {
        val slot = ImageSlot(ImageSlotKey(1, 1), null, MetadataState.Ready, DecodeState.Ready, null, null)
        val window = ViewerWindow(1, slot, slot, slot)
        rule.setContent {
            if (visible) Box(
                Modifier.size(400.dp)
                    .viewerPointerInput(window, geometry, true, motion, actions::add)
                    .testTag("viewer"),
            )
        }
    }

    @Test fun cancelAndDetachDoNotCommit() {
        setContent()
        rule.onNodeWithTag("viewer").performTouchInput {
            down(Offset(200f, 200f))
            moveTo(Offset(80f, 200f))
            cancel()
        }
        rule.runOnIdle { assertTrue(actions.isEmpty()) }
        rule.onNodeWithTag("viewer").performTouchInput {
            down(Offset(200f, 200f))
            moveTo(Offset(80f, 200f))
        }
        rule.runOnIdle { visible = false }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Test fun consecutiveGeometryChangesKeepActiveGestureRelinquished() {
        setContent()
        val viewer = rule.onNodeWithTag("viewer")
        viewer.performTouchInput { down(Offset(300f, 200f)) }
        rule.runOnIdle {
            geometry = GestureGeometry(GestureSize(401f, 400f), GestureSize(400f, 400f))
        }
        rule.waitForIdle()
        rule.runOnIdle {
            geometry = GestureGeometry(GestureSize(402f, 400f), GestureSize(400f, 400f))
        }
        rule.waitForIdle()
        viewer.performTouchInput {
            moveTo(Offset(80f, 200f))
            up()
        }
        rule.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Test fun normalSwipeCommitsTurn() {
        setContent()
        rule.onNodeWithTag("viewer").performTouchInput {
            down(Offset(300f, 200f))
            moveTo(Offset(80f, 200f))
            up()
        }
        rule.runOnIdle { assertTrue(actions.any { it is ViewerAction.Turn }) }
    }
}

private class PointerTestMotion : ViewerMotionController {
    private var frame = ViewerTransform()
    override fun snapshot() = frame
    override fun takeOver() = MotionSnapshot(frame, false, null)
    override fun apply(frame: ViewerTransform) { this.frame = frame }
    override fun cancel(reason: CancelReason) { frame = frame.copy(rawPageX = 0f, pullY = 0f) }
    override fun returnToCenter() = Unit
    override fun turn(transition: PageTransition) = Unit
    override fun glide(velocity: VelocityPx, bounds: PanBounds) = Unit
    override fun zoomTo(target: ZoomPanState) = Unit
}

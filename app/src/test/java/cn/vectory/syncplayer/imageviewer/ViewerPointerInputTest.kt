package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.ui.gesture.GesturePolicy
import cn.vectory.syncplayer.ui.gesture.VelocityPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerPointerInputTest {
    private val actions = mutableListOf<ViewerAction>()
    private val motion = TestMotion()
    private val geometry = GestureGeometry(GestureSize(1000f, 1000f), GestureSize(1000f, 1000f))
    private val current = slot(1)
    private val window = ViewerWindow(1, slot(0), current, slot(2))

    private fun slot(id: Long) = ImageSlot(
        ImageSlotKey(id, 1), null, MetadataState.Ready, DecodeState.Ready, null, null,
    )
    private fun session(inset: Float = 0f) = ViewerPointerSession(
        window, geometry, true, motion, actions::add,
        PointerSettings(GesturePolicy(10f, 100f, 40, 300, null), 1f, 50f, 8000f, inset, inset),
    )
    private fun point(x: Float, y: Float = 500f) = sample(1, x, y)

    @Test fun interruptedTurnTapResumesWithoutToggle() {
        val transition = PageTransition(1, window.current.key, requireNotNull(window.next).key, 1, PageDirection.Next)
        motion.interruptedTurn = transition
        val session = session()
        session.down(point(500f), 0)
        session.up(point(500f), 10)
        assertEquals(transition, motion.resumedTurn)
        assertEquals(null, session.deadline)
        assertTrue(actions.isEmpty())
    }

    @Test fun tapDuringGlideDoesNotToggle() {
        motion.gliding = true
        val session = session()
        session.down(point(500f), 0)
        session.up(point(500f), 10)
        assertEquals(null, session.deadline)
        assertTrue(actions.isEmpty())
    }

    @Test fun pauseBeforeReleaseDiscardsPageVelocity() {
        val session = session()
        session.down(point(500f), 0)
        session.move(listOf(point(470f)), 10)
        session.move(listOf(point(440f)), 20)
        session.up(point(440f), 200)
        assertEquals(0f, session.pageVelocity.x, 0f)
        assertFalse(actions.any { it is ViewerAction.Turn })
    }

    @Test fun changedPageDoesNotApplyOldTransform() {
        val session = session()
        session.down(point(500f), 0)
        session.move(listOf(point(450f)), 20)
        val nextFrame = ViewerTransform(zoom = ZoomPanState(2f, 50f, 0f))
        motion.frame = nextFrame
        session.update(window.copy(current = slot(3)), geometry, true, motion, actions::add)
        assertEquals(nextFrame, motion.frame)
    }

    @Test fun geometryChangeClampsCurrentMotionFrame() {
        val session = session()
        session.down(point(500f), 0)
        motion.frame = ViewerTransform(zoom = ZoomPanState(2f, 200f, 0f))
        val resized = GestureGeometry(GestureSize(1000f, 1000f), GestureSize(100f, 1000f))
        session.update(window, resized, true, motion, actions::add)
        assertEquals(resized.clamp(ZoomPanState(2f, 200f, 0f)), motion.frame.zoom)
    }

    @Test fun ambiguousEdgeMovementCanResolveVertical() {
        val session = session(40f)
        session.down(point(5f), 0)
        assertFalse(session.move(listOf(point(25f, 519f)), 10))
        assertTrue(session.move(listOf(point(30f, 560f)), 20))
        session.up(point(30f, 560f), 30)
        assertFalse(actions.any { it is ViewerAction.Turn })
    }

    @Test fun normalDragAppliesFinalPositionBeforeRelease() {
        val session = session()
        session.down(point(500f), 0)
        session.move(listOf(point(450f)), 20)
        session.up(point(350f), 40)
        assertTrue(actions.contains(ViewerAction.Turn(PageDirection.Next)))
    }

    @Test fun contentVelocityDoesNotBecomePageVelocityAtEdge() {
        motion.frame = ViewerTransform(ZoomPanState(2f, 0f, 0f))
        val session = session()
        session.down(point(800f), 0)
        session.move(listOf(point(600f)), 10)
        session.move(listOf(point(280f)), 20)
        session.up(point(280f), 30)
        assertEquals(0f, session.pageVelocity.x, 0f)
        assertFalse(actions.any { it is ViewerAction.Turn || it is ViewerAction.Boundary })
    }

    @Test fun cancelNeverCommits() {
        val session = session()
        session.down(point(500f), 0)
        session.move(listOf(point(350f)), 20)
        session.cancel(CancelReason.Platform)
        assertTrue(actions.isEmpty())
        assertEquals(0f, motion.frame.rawPageX, 0f)
    }

    @Test fun systemEdgeYieldsInwardButRetainsVerticalAndZeroInset() {
        val horizontal = session(40f)
        assertFalse(horizontal.down(point(5f), 0))
        assertFalse(horizontal.move(listOf(point(80f)), 20))
        horizontal.up(point(100f), 40)
        assertTrue(actions.isEmpty())
        val vertical = session(40f)
        vertical.down(point(5f), 50)
        assertTrue(vertical.move(listOf(point(5f, 560f)), 70))
        vertical.cancel(CancelReason.Platform)
        assertTrue(session().down(point(0f), 100))
    }

    @Test fun neighborChangesKeepSessionButCurrentChangeCancels() {
        val session = session()
        session.down(point(500f), 0)
        session.move(listOf(point(450f)), 20)
        val changedNeighbor = window.copy(next = window.next?.copy(decode = DecodeState.Loading))
        val sameGeometry = GestureGeometry(geometry.viewport, geometry.content)
        session.update(changedNeighbor, sameGeometry, true, motion, actions::add)
        session.up(point(350f), 40)
        assertTrue(actions.contains(ViewerAction.Turn(PageDirection.Next)))
        actions.clear()
        session.down(point(500f), 60)
        session.move(listOf(point(350f)), 80)
        session.update(window.copy(current = slot(3)), geometry, true, motion, actions::add)
        session.up(point(300f), 100)
        assertTrue(actions.isEmpty())
    }

    @Test fun tapTimeoutTokenAndDoubleTapAreExclusive() {
        val session = session()
        session.down(point(500f), 0)
        session.up(point(500f), 10)
        val first = requireNotNull(session.deadline)
        session.timeout(first.token + 1, first.atMs)
        assertTrue(actions.isEmpty())
        session.down(point(500f), 100)
        session.up(point(500f), 110)
        session.timeout(first.token, first.atMs)
        assertEquals(1, actions.count { it is ViewerAction.DoubleTap })
        assertFalse(actions.contains(ViewerAction.ToggleControls))
        session.down(point(500f), 500)
        session.up(point(500f), 510)
        val second = requireNotNull(session.deadline)
        session.timeout(second.token, second.atMs)
        assertEquals(1, actions.count { it == ViewerAction.ToggleControls })
    }
}

private class TestMotion : ViewerMotionController {
    var frame = ViewerTransform()
    var interruptedTurn: PageTransition? = null
    var resumedTurn: PageTransition? = null
    var gliding = false
    override fun snapshot() = frame
    override fun takeOver() = MotionSnapshot(frame, gliding, interruptedTurn)
    override fun apply(frame: ViewerTransform) { this.frame = frame }
    override fun cancel(reason: CancelReason) { frame = frame.copy(rawPageX = 0f, pullY = 0f) }
    override fun returnToCenter() = Unit
    override fun turn(transition: PageTransition) { resumedTurn = transition }
    override fun glide(velocity: VelocityPx, bounds: PanBounds) = Unit
    override fun zoomTo(target: ZoomPanState) = Unit
}

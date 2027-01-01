package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.ui.theme.MotionTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerMotionOwnershipTest {
    private val transition = PageTransition(1, ImageSlotKey(1, 1), ImageSlotKey(2, 1), 1, PageDirection.Next)

    @Test fun newAnimationInvalidatesOldCompletion() {
        val guard = MotionTokenGuard()
        val old = guard.begin(turn = transition)
        val current = guard.begin()
        assertFalse(guard.finish(old))
        assertTrue(guard.finish(current))
    }

    @Test fun takeoverReportsActiveMotionAndPreservesFrame() {
        val guard = MotionTokenGuard()
        val frame = ViewerTransform(rawPageX = 42f)
        val glide = guard.begin(glide = true)
        val snapshot = guard.takeOver(frame)
        assertEquals(frame, snapshot.transform)
        assertTrue(snapshot.wasGliding)
        assertNull(snapshot.interruptedTurn)
        assertFalse(guard.finish(glide))
        guard.begin(turn = transition)
        val turn = guard.takeOver(frame)
        assertFalse(turn.wasGliding)
        assertEquals(transition, turn.interruptedTurn)
    }

    @Test fun cancelInvalidatesLateCompletion() {
        val guard = MotionTokenGuard()
        val old = guard.begin(turn = transition)
        guard.begin()
        assertFalse(guard.finish(old))
    }

    @Test fun turnDirectionAndDurationAreBounded() {
        assertEquals(100f, turnTarget(PageDirection.Previous, 100f), 0f)
        assertEquals(-100f, turnTarget(PageDirection.Next, 100f), 0f)
        assertEquals(MotionTokens.FastMs, turnDuration(0))
        assertEquals(MotionTokens.StandardMs, turnDuration(MotionTokens.StandardMs))
        assertEquals(MotionTokens.EmphasisMs, turnDuration(1000))
    }
}

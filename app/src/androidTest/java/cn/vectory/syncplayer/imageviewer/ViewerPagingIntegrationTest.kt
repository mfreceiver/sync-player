package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerPagingIntegrationTest {
    @get:Rule val rule = createComposeRule()

    @Test fun turnCommitsOnceAndNextBoundaryDoesNotCommit() {
        val initial = motionTestWindow()
        val next = initial.current.copy(key = ImageSlotKey(2L, 2L))
        var window by mutableStateOf(initial.copy(next = next))
        var turns = 0
        var boundaries = 0
        rule.setContent {
            ZoomableImage(
                window = window, controlsVisible = true, onSingleTap = {},
                onTurnCommitted = {
                    turns++
                    window = ViewerWindow(window.revision, window.current, next, null)
                    true
                },
                onBoundary = { boundaries++ }, onDismiss = {},
                beginDecode = { _, _, _, _ -> null }, completeDecode = { _, _, _ -> false },
                modifier = Modifier.fillMaxSize().testTag("paging"),
            )
        }
        val node = rule.onNodeWithTag("paging")
        node.performTouchInput { swipe(center, center - Offset(width * 0.4f, 0f), 200) }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, turns); assertEquals(next.key, window.current.key) }
        node.performTouchInput { swipe(center, center - Offset(width * 0.4f, 0f), 200) }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, turns); assertEquals(1, boundaries) }
    }
    @Test fun failedPageCanTurnAndBoundaryDragIsResisted() {
        val initial = motionTestWindow()
        val failed = initial.current.copy(metadata = MetadataState.Failed, decode = DecodeState.Failed)
        val target = initial.current.copy(key = ImageSlotKey(2L, 2L))
        val window = initial.copy(current = failed, next = target)
        var committed: PageTransition? = null
        rule.setContent {
            ZoomableImage(
                window = window, controlsVisible = true, onSingleTap = {},
                onTurnCommitted = { committed = it; true }, onBoundary = {}, onDismiss = {},
                beginDecode = { _, _, _, _ -> null }, completeDecode = { _, _, _ -> false },
                modifier = Modifier.fillMaxSize().testTag("failed"),
            )
        }
        rule.onNodeWithTag("failed").performTouchInput {
            swipe(center, center - Offset(width * 0.4f, 0f), 200)
        }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(target.key, committed?.target) }
        val offsets = computeSlotOffsets(300f, 1000f, PageAvailability(false, true), 72f)
        assertTrue(offsets.visiblePageX > 0f && offsets.visiblePageX < 72f)
    }

}

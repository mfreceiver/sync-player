package cn.vectory.syncplayer.imageviewer

import androidx.compose.animation.core.snap
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerMotionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun panGlidesAlongAnEdgeAndStopsWithinContent() {
        lateinit var zoom: ViewerZoom
        rule.setContent {
            val scope = rememberCoroutineScope()
            val decay = rememberSplineBasedDecay<Float>()
            zoom = remember { ViewerZoom(scope, decay, snap(), snap()) }
        }
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { zoom.fling(GesturePoint(-5000f, 5000f), PanBounds(20f, 500f)) }
        rule.mainClock.advanceTimeBy(64)
        val during = rule.runOnIdle { zoom.current() }
        assertEquals(-20f, during.offsetX, 0.01f)
        assertTrue(during.offsetY > 0f && during.offsetY < 500f)
        rule.mainClock.advanceTimeBy(2000)
        rule.runOnIdle {
            assertEquals(500f, zoom.current().offsetY, 0.01f)
            assertEquals(0f, zoom.edgeDragState.value, 0.01f)
        }
    }

    @Test fun touchDuringFlingStopsWithoutPagingOrTogglingControls() {
        var actions = 0
        rule.setContent {
            ZoomableImage(
                window = motionTestWindow(), controlsVisible = true,
                onSingleTap = { actions++ }, onTurnCommitted = { actions++; true },
                onBoundary = { actions++ }, onDismiss = { actions++ },
                beginDecode = { _, _, _, _ -> null }, completeDecode = { _, _, _ -> false },
                modifier = Modifier.fillMaxSize().testTag("viewer"),
            )
        }
        val viewer = rule.onNodeWithTag("viewer")
        viewer.performTouchInput { doubleClick(center) }
        rule.mainClock.advanceTimeBy(500)
        rule.mainClock.autoAdvance = false
        viewer.performTouchInput { swipe(center, center - Offset(width * .2f, 0f), 90) }
        rule.mainClock.advanceTimeBy(48)
        viewer.performTouchInput {
            down(center)
            up()
        }
        rule.mainClock.advanceTimeBy(1000)
        rule.runOnIdle { assertEquals(0, actions) }
    }
}

internal fun motionTestWindow(): ViewerWindow {
    val key = ImageSlotKey(1L, 1L)
    val entity = VideoItemEntity(id = 1L, relativePath = "image.jpg", fileName = "image.jpg", fileSize = 1L)
    val slot = ImageSlot(key, entity, MetadataState.Ready, DecodeState.Ready, null, GestureSize(1000f, 1000f))
    return ViewerWindow(1L, null, slot, null)
}

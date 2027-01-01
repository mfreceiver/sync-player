package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewerSemanticsTest {
    @get:Rule val rule = createComposeRule()

    private fun slot(
        id: Long,
        metadata: MetadataState = MetadataState.Ready,
        decode: DecodeState = DecodeState.Ready,
    ): ImageSlot = ImageSlot(
        key = ImageSlotKey(id, id),
        entity = VideoItemEntity(
            id = id,
            relativePath = "$id.jpg",
            fileName = "$id.jpg",
            fileSize = 1,
        ),
        metadata = metadata,
        decode = decode,
        decodeKey = null,
        intrinsic = null,
    )

    private fun customActions() =
        rule.onNodeWithTag("viewer").fetchSemanticsNode().config[SemanticsActions.CustomActions]

    @Test fun readyMiddlePageExposesAllActionsAndInvokesCallbacks() {
        val zoomChanges = mutableListOf<Float>()
        val turns = mutableListOf<PageDirection>()
        var toggles = 0
        val window = ViewerWindow(1, slot(1), slot(2), slot(3))
        rule.setContent {
            Box(
                Modifier
                    .size(100.dp)
                    .viewerSemantics(
                        window = window,
                        controlsVisible = true,
                        scale = { 2f },
                        onToggle = { toggles++ },
                        onZoomBy = { zoomChanges += it },
                        onTurn = { direction ->
                            turns += direction
                            true
                        },
                    )
                    .testTag("viewer"),
            )
        }
        val config = rule.onNodeWithTag("viewer").fetchSemanticsNode().config
        val actions = config[SemanticsActions.CustomActions]
        assertEquals(4, actions.size)
        val description = config[SemanticsProperties.ContentDescription]
        assertEquals(listOf("2.jpg"), description)
        assertFalse(description.any { it.contains("1.jpg") || it.contains("3.jpg") })
        actions.forEach { assertTrue(it.action()) }
        assertEquals(listOf(2f, 0.5f), zoomChanges)
        assertEquals(listOf(PageDirection.Previous, PageDirection.Next), turns)
        val click = config[SemanticsActions.OnClick].action
        assertTrue(click != null && click.invoke())
        assertEquals(1, toggles)
    }

    @Test fun failedPageDisablesZoomButKeepsAvailableNeighborNavigation() {
        val zoomChanges = mutableListOf<Float>()
        val turns = mutableListOf<PageDirection>()
        val current = slot(2, decode = DecodeState.Failed)
        val window = ViewerWindow(1, slot(1), current, slot(3))
        rule.setContent {
            Box(
                Modifier
                    .size(100.dp)
                    .viewerSemantics(
                        window = window,
                        controlsVisible = false,
                        scale = { 2f },
                        onToggle = {},
                        onZoomBy = { zoomChanges += it },
                        onTurn = { direction ->
                            turns += direction
                            direction == PageDirection.Next
                        },
                    )
                    .testTag("viewer"),
            )
        }
        val actions = customActions()
        assertEquals(2, actions.size)
        val results = actions.map { it.action() }
        assertEquals(1, results.count { it })
        assertEquals(setOf(PageDirection.Previous, PageDirection.Next), turns.toSet())
        assertTrue(zoomChanges.isEmpty())
    }

    @Test fun scaleChangesUpdateAvailableZoomActions() {
        val scale = mutableStateOf(ImageViewerZoom.MinScale)
        val window = ViewerWindow(1, slot(1), slot(2), slot(3))
        rule.setContent {
            Box(
                Modifier
                    .size(100.dp)
                    .viewerSemantics(
                        window = window,
                        controlsVisible = true,
                        scale = { scale.value },
                        onToggle = {},
                        onZoomBy = {},
                        onTurn = { true },
                    )
                    .testTag("viewer"),
            )
        }
        rule.waitForIdle()
        assertEquals(3, customActions().size)
        rule.runOnIdle { scale.value = 2f }
        rule.waitForIdle()
        assertEquals(4, customActions().size)
        rule.runOnIdle { scale.value = ImageViewerZoom.MaxScale }
        rule.waitForIdle()
        assertEquals(3, customActions().size)
    }

    @Test fun pageTranslationDoesNotRecomposeSemantics() {
        val frame = mutableStateOf(ViewerTransform())
        val window = ViewerWindow(1, slot(1), slot(2), slot(3))
        var compositions = 0
        rule.setContent {
            SideEffect { compositions++ }
            Box(
                Modifier.size(100.dp).viewerSemantics(
                    window, true, { frame.value.zoom.scale }, {}, {}, { true },
                ).testTag("viewer"),
            )
        }
        rule.waitForIdle()
        val before = compositions
        rule.runOnIdle { frame.value = frame.value.copy(rawPageX = 30f) }
        rule.waitForIdle()
        assertEquals(before, compositions)
        assertEquals(3, customActions().size)
    }

    @Test fun childNeighborDescriptionsAreNotExposedInSemanticsTree() {
        val window = ViewerWindow(1, slot(1), slot(2), slot(3))
        rule.setContent {
            Box(
                Modifier
                    .size(100.dp)
                    .viewerSemantics(
                        window = window,
                        controlsVisible = true,
                        scale = { 1f },
                        onToggle = {},
                        onZoomBy = {},
                        onTurn = { true },
                    )
                    .testTag("viewer"),
            ) {
                Text("1.jpg")
                Text("3.jpg")
            }
        }
        val config = rule.onNodeWithTag("viewer").fetchSemanticsNode().config
        assertEquals(listOf("2.jpg"), config[SemanticsProperties.ContentDescription])
        rule.onNodeWithText("1.jpg").assertDoesNotExist()
        rule.onNodeWithText("3.jpg").assertDoesNotExist()
    }
}

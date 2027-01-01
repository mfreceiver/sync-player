package cn.vectory.syncplayer.player

import android.graphics.Rect
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.imageviewer.ImageChromeLayout
import cn.vectory.syncplayer.imageviewer.ImageLoadingIndicator
import cn.vectory.syncplayer.imageviewer.ImageOverlay
import cn.vectory.syncplayer.imageviewer.ImageOverlayHost
import cn.vectory.syncplayer.imageviewer.ImageTopBar
import cn.vectory.syncplayer.ui.components.showTrashUndoSnackbar
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = NoOpTestApp::class, qualifiers = "w800dp-h1280dp")
class MediaOverlayClockTest {
    @get:Rule val composeRule = createComposeRule()

    private fun dispatchInsets(top: Int = 0, navBottom: Int = 0) {
        composeRule.runOnIdle {
            val cutout = DisplayCutoutCompat(Rect(0, top, 0, 0), emptyList())
            val insets = WindowInsetsCompat.Builder()
                .setDisplayCutout(cutout)
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBottom))
                .build().toWindowInsets()!!
            val content = (composeRule as AndroidComposeTestRule<*, *>).activity
                .findViewById<View>(android.R.id.content)
            content.dispatchApplyWindowInsets(insets)
        }
    }

    private fun assertClearOfTopBar(topBarTag: String, pillTag: String, lineTag: String? = null) {
        val barBottom = composeRule.onNodeWithTag(topBarTag).fetchSemanticsNode().boundsInRoot.bottom
        val pillTop = composeRule.onNodeWithTag(pillTag).fetchSemanticsNode().boundsInRoot.top
        assertTrue("pill top ($pillTop) must clear $topBarTag bottom ($barBottom)", pillTop >= barBottom - 0.5f)
        if (lineTag != null) {
            val lineBounds = composeRule.onNodeWithTag(lineTag).fetchSemanticsNode().boundsInRoot
            val visualLineTop = lineBounds.center.y - composeRule.density.density
            assertTrue(
                "line visual top ($visualLineTop, bounds=$lineBounds) must clear $topBarTag bottom ($barBottom)",
                visualLineTop >= barBottom - 0.5f,
            )
        }
    }

    private fun countBrightPixels(
        pixels: androidx.compose.ui.graphics.PixelMap,
        xRange: IntRange,
    ): Int {
        var count = 0
        for (y in 0 until pixels.height) {
            for (x in xRange) {
                val c = pixels[x, y]
                if (c.red > 0.02f || c.green > 0.02f || c.blue > 0.02f) count++
            }
        }
        return count
    }

    @Test fun imageTopBarExitReversalAndResizeNeverOverlapSameFrame() {
        var visible by mutableStateOf(true)
        var containerWidth by mutableStateOf(800.dp)
        var fontScale by mutableStateOf(1f)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, fontScale)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    Box(Modifier.width(containerWidth).fillMaxSize()) {
                        ImageChromeLayout(
                            loadingIsTopLine = true,
                            topBar = {
                                AnimatedVisibility(
                                    visible = visible,
                                    enter = fadeIn(tween(120)) + slideInVertically(tween(200)) { -it },
                                    exit = fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it },
                                ) { ImageTopBar("long_photo_name_for_wrap_test.jpg", false, {}, {}, false, {}, {}) }
                            },
                            loadingIndicator = {
                                ImageLoadingIndicator(true, false, visible, 0, applyTopOffset = false)
                            },
                            topOverlay = { ImageOverlayHost(ImageOverlay.Next, applyTopOffset = false) },
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertClearOfTopBar("image_top_island", "image_feedback_pill", "image_loading_indicator")

        composeRule.runOnIdle { visible = false }
        repeat(3) {
            composeRule.mainClock.advanceTimeBy(20L)
            assertClearOfTopBar("image_top_island", "image_feedback_pill", "image_loading_indicator")
        }
        composeRule.runOnIdle { visible = true }
        repeat(4) {
            composeRule.mainClock.advanceTimeBy(20L)
            assertClearOfTopBar("image_top_island", "image_feedback_pill", "image_loading_indicator")
        }
        composeRule.runOnIdle { visible = false }
        composeRule.mainClock.advanceTimeBy(400L)
        assertEquals(0, composeRule.onAllNodesWithTag("image_top_island").fetchSemanticsNodes().size)

        composeRule.runOnIdle { containerWidth = 320.dp; fontScale = 1.8f; visible = true }
        composeRule.mainClock.advanceTimeByFrame()
        assertClearOfTopBar("image_top_island", "image_feedback_pill", "image_loading_indicator")
    }

    @Test fun playerTopBarExitReversalAndResizeNeverOverlapSameFrame() {
        var visible by mutableStateOf(true)
        var containerWidth by mutableStateOf(800.dp)
        var fontScale by mutableStateOf(1f)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, fontScale)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    val snackbarHostState = remember { SnackbarHostState() }
                    Box(Modifier.width(containerWidth).fillMaxSize()) {
                        PlayerScreenChromeLayout(
                            overlayState = PlayerOverlayUiState(overlay = PlayerOverlay.Next),
                            rippleEvent = null,
                            snackbarHostState = snackbarHostState,
                            topChrome = { PlayerTopChrome("very_long_video_filename_2027.mp4", visible) {} },
                            bottomChrome = {},
                            settingsModal = {},
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertClearOfTopBar("player_top_island", "player_feedback_pill")

        composeRule.runOnIdle { visible = false }
        composeRule.mainClock.advanceTimeBy(40L)
        assertClearOfTopBar("player_top_island", "player_feedback_pill")

        composeRule.runOnIdle { visible = true; containerWidth = 320.dp; fontScale = 1.8f }
        composeRule.mainClock.advanceTimeByFrame()
        assertClearOfTopBar("player_top_island", "player_feedback_pill")
    }

    @Test fun playerSnackbarClearsBottomChromeDuringExitMinimizedLineAndSeekWakeup() {
        val vm = mockk<PlayerViewModel>(relaxed = true)
        val player = mockk<ExoPlayer>(relaxed = true)
        every { vm.currentPosition } returns MutableStateFlow(10_000L)
        every { vm.seekPresentation } returns MutableStateFlow(SeekPresentation())
        every { vm.uiState } returns MutableStateFlow(PlayerUiState(playbackSpeed = 1f))
        var visibility by mutableStateOf(resolveAuroraChromeVisibility(showControls = true, SeekSource.NONE))
        val navPx = 60
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) { snackbarHostState.showTrashUndoSnackbar("trash", "undo") }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    PlayerScreenChromeLayout(
                        overlayState = PlayerOverlayUiState(),
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        topChrome = {},
                        bottomChrome = {
                            PlayerBottomChrome(
                                visibility, 60_000L, true, {}, {}, {}, {}, null, null,
                                false, {}, {}, {}, vm, player,
                            )
                        },
                        settingsModal = {},
                    )
                }
            }
        }
        dispatchInsets(navBottom = navPx)
        composeRule.mainClock.advanceTimeBy(16L)
        composeRule.mainClock.advanceTimeBy(16L)
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        fun snackBottom() =
            composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot.bottom
        val visibleSnackBottom = snackBottom()
        val gapPx = 8f * composeRule.density.density

        composeRule.runOnIdle { visibility = resolveAuroraChromeVisibility(showControls = false, SeekSource.NONE) }
        composeRule.mainClock.advanceTimeBy(40L)
        val fadingSnackBottom = snackBottom()
        assertEquals("snackbar must not drop during fade-out", visibleSnackBottom, fadingSnackBottom, 1f)

        composeRule.mainClock.advanceTimeBy(400L)
        val hiddenSnackBottom = snackBottom()
        assertEquals("nav inset counted once above 1dp line", frame.bottom - navPx - gapPx, hiddenSnackBottom, 1.5f)

        composeRule.runOnIdle { visibility = resolveAuroraChromeVisibility(showControls = false, SeekSource.GESTURE) }
        var sawSeekProgress = false
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            val progressNodes = composeRule.onAllNodesWithTag("player_aurora_progress_zone").fetchSemanticsNodes()
            val currentSnackBottom = snackBottom()
            if (progressNodes.isNotEmpty()) {
                sawSeekProgress = true
                val progressTop = progressNodes.first().boundsInRoot.top
                assertTrue(
                    "snackbar ($currentSnackBottom) must clear progress zone top ($progressTop)",
                    currentSnackBottom <= progressTop + 0.5f,
                )
            }
        }
        assertTrue("progress zone must appear after seek wakeup", sawSeekProgress)
    }

    private fun advanceFrames(count: Int) {
        repeat(count) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
    }

    @Test fun sideOverlayKeepsExitingContentAnchoredToOriginEdge() {
        var overlay by mutableStateOf<PlayerOverlay?>(PlayerOverlay.Skip(-10_000L))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraSideOverlay(overlay)
                }
            }
        }
        advanceFrames(15)
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot

        // 1. Backward skip -> forward skip: exiting negative stays left, entering positive stays right.
        composeRule.runOnIdle { overlay = PlayerOverlay.Skip(10_000L) }
        advanceFrames(3)
        val skipNodes = composeRule.onAllNodesWithTag("player_feedback_pill").fetchSemanticsNodes()
        assertEquals("skipNodes=${skipNodes.map { it.boundsInRoot }}", 2, skipNodes.size)
        assertTrue(skipNodes.minOf { it.boundsInRoot.center.x } < frame.center.x)
        assertTrue(skipNodes.maxOf { it.boundsInRoot.center.x } > frame.center.x)

        // 2. Brightness (left) -> Volume (right): exiting brightness stays left, entering volume stays right.
        advanceFrames(15)
        composeRule.runOnIdle { overlay = PlayerOverlay.Brightness(40) }
        advanceFrames(15)
        assertEquals(1, composeRule.onAllNodesWithTag("player_side_level").fetchSemanticsNodes().size)
        composeRule.runOnIdle { overlay = PlayerOverlay.Volume(70) }
        advanceFrames(3)
        val levelNodes = composeRule.onAllNodesWithTag("player_side_level").fetchSemanticsNodes()
        assertEquals("levelNodes=${levelNodes.map { it.boundsInRoot }}", 2, levelNodes.size)
        assertTrue(levelNodes.minOf { it.boundsInRoot.center.x } < frame.center.x)
        assertTrue(levelNodes.maxOf { it.boundsInRoot.center.x } > frame.center.x)

        // 3. Left skip -> null: exiting skip stays on the left edge while fading out.
        advanceFrames(15)
        composeRule.runOnIdle { overlay = PlayerOverlay.Skip(-10_000L) }
        advanceFrames(15)
        composeRule.runOnIdle { overlay = null }
        advanceFrames(3)
        val exiting = composeRule.onAllNodesWithTag("player_feedback_pill").fetchSemanticsNodes()
        assertEquals("exiting=${exiting.map { it.boundsInRoot }}", 1, exiting.size)
        assertTrue(exiting.first().boundsInRoot.center.x < frame.center.x)
    }

    private fun mockedPlayerChromeDeps(): Pair<PlayerViewModel, ExoPlayer> {
        val vm = mockk<PlayerViewModel>(relaxed = true)
        val player = mockk<ExoPlayer>(relaxed = true)
        every { vm.currentPosition } returns MutableStateFlow(10_000L)
        every { vm.seekPresentation } returns MutableStateFlow(SeekPresentation())
        every { vm.uiState } returns MutableStateFlow(PlayerUiState(playbackSpeed = 1f))
        return vm to player
    }

    private fun pillTopPx(): Float =
        composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.top

    private fun snackBottomPx(): Float =
        composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot.bottom

    @Test fun playerChromeExitInvalidatesSnapshotOnWidthAndInsetChange() {
        val (vm, player) = mockedPlayerChromeDeps()
        var visible by mutableStateOf(true)
        var containerWidth by mutableStateOf(800.dp)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) { snackbarHostState.showTrashUndoSnackbar("trash", "undo") }
                Box(Modifier.width(containerWidth).fillMaxSize().testTag("player_frame")) {
                    PlayerScreenChromeLayout(
                        overlayState = PlayerOverlayUiState(overlay = PlayerOverlay.Next),
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        topChrome = { PlayerTopChrome("very_long_video_filename_2027.mp4", visible) {} },
                        bottomChrome = {
                            PlayerBottomChrome(
                                resolveAuroraChromeVisibility(showControls = visible, SeekSource.NONE),
                                60_000L, true, {}, {}, {}, {}, null, null, false, {}, {}, {}, vm, player,
                            )
                        },
                        settingsModal = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        val density = composeRule.density.density
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val visiblePillTop = pillTopPx()
        val visibleSnackBottom = snackBottomPx()

        composeRule.runOnIdle { visible = false }
        composeRule.mainClock.advanceTimeBy(40L)
        composeRule.runOnIdle { containerWidth = 360.dp }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("top pill must drop to compact margin on resize mid-exit", 12f * density, pillTopPx(), 1.5f)
        assertTrue(
            "snackbar must drop after bottom snapshot invalidated (${snackBottomPx()} vs $visibleSnackBottom)",
            snackBottomPx() > visibleSnackBottom + 20f,
        )

        composeRule.runOnIdle { visible = true }
        advanceFrames(4)
        assertTrue("restored top pill must clear visible top bar", pillTopPx() >= visiblePillTop - 2f)

        composeRule.runOnIdle { visible = false }
        composeRule.mainClock.advanceTimeBy(40L)
        dispatchInsets(top = 96, navBottom = 72)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("compact margin over new top inset", 96 + 12f * density, pillTopPx(), 1.5f)
        assertEquals("new nav bottom + gap", frame.bottom - 72 - 8f * density, snackBottomPx(), 1.5f)

        composeRule.runOnIdle { visible = true }
        advanceFrames(4)
        assertClearOfTopBar("player_top_island", "player_feedback_pill")
        val progressTop = composeRule.onNodeWithTag("player_aurora_progress_zone").fetchSemanticsNode().boundsInRoot.top
        assertTrue("snackbar must clear progress zone after reversal", snackBottomPx() <= progressTop + 0.5f)
    }

    @Test fun sideOverlayStaysOnPhysicalSidesUnderRtl() {
        var overlay by mutableStateOf<PlayerOverlay?>(PlayerOverlay.Brightness(40))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().testTag("player_frame")) {
                        AuroraSideOverlay(overlay)
                    }
                }
            }
        }
        advanceFrames(15)
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot

        val brightness = composeRule.onNodeWithTag("player_side_level").fetchSemanticsNode().boundsInRoot
        assertTrue("brightness must remain on physical left in RTL", brightness.center.x < frame.center.x)

        composeRule.runOnIdle { overlay = PlayerOverlay.Volume(70) }
        advanceFrames(3)
        val levels = composeRule.onAllNodesWithTag("player_side_level").fetchSemanticsNodes()
        assertEquals(2, levels.size)
        assertTrue(
            "exiting brightness stays on physical left",
            levels.minOf { it.boundsInRoot.center.x } < frame.center.x,
        )
        assertTrue(
            "entering volume stays on physical right",
            levels.maxOf { it.boundsInRoot.center.x } > frame.center.x,
        )

        advanceFrames(15)
        composeRule.runOnIdle { overlay = PlayerOverlay.Skip(-10_000L) }
        advanceFrames(15)
        val negSkip = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot
        assertTrue("negative skip must remain on physical left in RTL", negSkip.center.x < frame.center.x)

        composeRule.runOnIdle { overlay = PlayerOverlay.Skip(10_000L) }
        advanceFrames(3)
        val skips = composeRule.onAllNodesWithTag("player_feedback_pill").fetchSemanticsNodes()
        assertEquals(2, skips.size)
        assertTrue("exiting negative skip stays left", skips.minOf { it.boundsInRoot.center.x } < frame.center.x)
        assertTrue("entering positive skip stays right", skips.maxOf { it.boundsInRoot.center.x } > frame.center.x)
    }

    @Test fun imageOverlayHostShowsImmediatelyAndRetainsValueOnExit() {
        var overlay by mutableStateOf<ImageOverlay?>(null)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    ImageOverlayHost(overlay = overlay, controlsVisible = false, topBarHeightPx = 0)
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, composeRule.onAllNodesWithTag("image_feedback_pill").fetchSemanticsNodes().size)

        composeRule.runOnIdle { overlay = ImageOverlay.Next }
        advanceFrames(2)
        assertEquals(1, composeRule.onAllNodesWithTag("image_feedback_pill").fetchSemanticsNodes().size)

        composeRule.runOnIdle { overlay = null }
        composeRule.mainClock.advanceTimeBy(40L)
        assertEquals(1, composeRule.onAllNodesWithTag("image_feedback_pill").fetchSemanticsNodes().size)

        composeRule.mainClock.advanceTimeBy(300L)
        assertEquals(0, composeRule.onAllNodesWithTag("image_feedback_pill").fetchSemanticsNodes().size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun doubleTapRippleResetsRadiusAtomicallyOnNewSequenceAndUnmounts() {
        var event by mutableStateOf<RippleEvent?>(RippleEvent(1L, 0.25f, 0.5f))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.size(200.dp).background(Color.Black).testTag("ripple_box")) {
                    DoubleTapRipple(event)
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(130L)
        val beforePixels = composeRule.onNodeWithTag("ripple_box").captureToImage().toPixelMap()
        val halfWidth = beforePixels.width / 2
        assertTrue(
            "first sequence must draw visibly on left half before reset",
            countBrightPixels(beforePixels, 0 until halfWidth) > 0,
        )
        assertEquals(0, countBrightPixels(beforePixels, halfWidth until beforePixels.width))

        composeRule.runOnIdle { event = RippleEvent(2L, 0.75f, 0.5f) }
        composeRule.mainClock.advanceTimeByFrame()
        val resetPixels = composeRule.onNodeWithTag("ripple_box").captureToImage().toPixelMap()
        assertEquals(
            "old sequence must clear immediately on new sequence",
            0,
            countBrightPixels(resetPixels, 0 until halfWidth),
        )
        assertEquals(
            "new sequence must start from radius 0 without leaking previous ripple",
            0,
            countBrightPixels(resetPixels, halfWidth until resetPixels.width),
        )

        composeRule.mainClock.advanceTimeBy(130L)
        val afterPixels = composeRule.onNodeWithTag("ripple_box").captureToImage().toPixelMap()
        assertTrue(
            "new sequence must draw visibly on right half",
            countBrightPixels(afterPixels, halfWidth until afterPixels.width) > 0,
        )

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithTag("player_double_tap_ripple").assertDoesNotExist()
        assertEquals(0, composeRule.onAllNodesWithTag("player_double_tap_ripple").fetchSemanticsNodes().size)
    }
}

package cn.vectory.syncplayer.player

import android.graphics.Rect
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.imageviewer.ImageChromeLayout
import cn.vectory.syncplayer.imageviewer.ImageLoadFailedCard
import cn.vectory.syncplayer.imageviewer.ImageLoadingIndicator
import cn.vectory.syncplayer.imageviewer.ImageOverlay
import cn.vectory.syncplayer.imageviewer.ImageOverlayHost
import cn.vectory.syncplayer.imageviewer.ImageSlotKey
import cn.vectory.syncplayer.imageviewer.ImageTopBar
import cn.vectory.syncplayer.ui.components.showTrashUndoSnackbar
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = NoOpTestApp::class, qualifiers = "w800dp-h1280dp")
class MediaOverlayPositionTest {
    @get:Rule val composeRule = createComposeRule()

    private fun dispatchInsets(
        top: Int = 0,
        left: Int = 0,
        right: Int = 0,
        status: Int = 0,
        navBottom: Int = 0,
    ) {
        composeRule.runOnIdle {
            val cutout = DisplayCutoutCompat(Rect(left, top, right, 0), emptyList())
            val insets = WindowInsetsCompat.Builder()
                .setDisplayCutout(cutout)
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, status, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBottom))
                .build().toWindowInsets()!!
            val content = (composeRule as AndroidComposeTestRule<*, *>).activity
                .findViewById<View>(android.R.id.content)
            content.dispatchApplyWindowInsets(insets)
        }
        composeRule.waitForIdle()
    }

    private fun assertTopSafeCenteredBelow(
        frameTag: String,
        topBarTag: String?,
        pillTag: String,
        leftInset: Int = 0,
        rightInset: Int = 0,
    ) {
        val frame = composeRule.onNodeWithTag(frameTag).fetchSemanticsNode().boundsInRoot
        val pill = composeRule.onNodeWithTag(pillTag).fetchSemanticsNode().boundsInRoot
        if (topBarTag != null) {
            val topBar = composeRule.onNodeWithTag(topBarTag).fetchSemanticsNode().boundsInRoot
            assertTrue("pill top (${pill.top}) must clear top bar (${topBar.bottom})", pill.top >= topBar.bottom)
        }
        assertTrue(
            "pill bottom (${pill.bottom}) must stay above center (${frame.center.y})",
            pill.bottom < frame.center.y,
        )
        val safeLeft = frame.left + leftInset
        val safeRight = frame.right - rightInset
        assertTrue("pill left (${pill.left}) must clear left cutout ($safeLeft)", pill.left >= safeLeft)
        assertTrue("pill right (${pill.right}) must clear right cutout ($safeRight)", pill.right <= safeRight)
        val safeCenterX = (safeLeft + safeRight) / 2f
        assertEquals(safeCenterX, pill.center.x, 1.5f)
    }

    @Test fun playerTopOverlaysClearTopBarAndRespectAsymmetricCutout() {
        composeRule.setContent {
            MaterialTheme {
                var topBarHeight by remember { mutableIntStateOf(0) }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraTopRow("video.mp4", true, onHeightChanged = { topBarHeight = it }) {}
                    AuroraPill(PlayerOverlay.Next, controlsVisible = true, topBarHeightPx = topBarHeight)
                }
            }
        }
        dispatchInsets(top = 64, left = 24, right = 0, status = 80)
        assertTopSafeCenteredBelow("player_frame", "player_top_island", "player_feedback_pill", leftInset = 24)
    }

    @Test fun playerSkipOverlaysRemainSideAnchoredWithPoliteLiveRegion() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraPill(PlayerOverlay.Skip(-10_000L))
                }
            }
        }
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val node = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode()
        val pill = node.boundsInRoot
        assertTrue("backward skip stays on left half", pill.center.x < frame.center.x)
        assertEquals(frame.center.y, pill.center.y, 1f)
        assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test fun playerRightSkipOverlayRemainsOnRightSideNearMiddle() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraPill(PlayerOverlay.Skip(10_000L))
                }
            }
        }
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val pill = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot
        assertTrue("forward skip stays on right half", pill.center.x > frame.center.x)
        assertEquals(frame.center.y, pill.center.y, 1f)
    }

    @Test fun playerNonSideOverlaysUseTopCenterAlignmentAndPoliteLiveRegion() {
        val overlays = listOf(
            PlayerOverlay.Next,
            PlayerOverlay.Previous,
            PlayerOverlay.NoNext,
            PlayerOverlay.NoPrevious,
            PlayerOverlay.Orientation(OrientationMode.FULLSCREEN),
            PlayerOverlay.Orientation(OrientationMode.ROTATION),
        )
        var current by mutableStateOf(overlays.first())
        composeRule.setContent {
            MaterialTheme {
                var topBarHeight by remember { mutableIntStateOf(0) }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraTopRow("video.mp4", true, onHeightChanged = { topBarHeight = it }) {}
                    AuroraPill(current, controlsVisible = true, topBarHeightPx = topBarHeight)
                }
            }
        }
        overlays.forEach { overlay ->
            composeRule.runOnIdle { current = overlay }
            composeRule.waitForIdle()
            assertTopSafeCenteredBelow("player_frame", "player_top_island", "player_feedback_pill")
            val region = composeRule.onNodeWithTag("player_feedback_pill")
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)
            assertEquals(LiveRegionMode.Polite, region)
        }
    }

    @Test fun imageViewerOverlayClearsTopBarAndRespectsAsymmetricCutout() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("image_frame")) {
                    ImageChromeLayout(
                        loadingIsTopLine = false,
                        topBar = { ImageTopBar("photo.jpg", false, {}, {}, false, {}, {}) },
                        loadingIndicator = {},
                        topOverlay = { ImageOverlayHost(ImageOverlay.Next, applyTopOffset = false) },
                    )
                }
            }
        }
        dispatchInsets(top = 64, left = 24, right = 0, status = 80)
        assertTopSafeCenteredBelow("image_frame", "image_top_island", "image_feedback_pill", leftInset = 24)
        val region = composeRule.onNodeWithTag("image_feedback_pill")
            .fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)
        assertEquals(LiveRegionMode.Polite, region)
    }

    @Test fun largeFontsDynamicallyPushTopFeedbackBelowExpandedBars() {
        val longName = "very_long_media_filename_that_triggers_tall_top_bar_at_large_font_scales_2027.mp4"
        var fontScale by mutableStateOf(1.5f)
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, fontScale)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    var playerTopHeight by remember { mutableIntStateOf(0) }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(500.dp).testTag("player_box")) {
                            AuroraTopRow(longName, true, onHeightChanged = { playerTopHeight = it }) {}
                            AuroraPill(PlayerOverlay.Next, controlsVisible = true, topBarHeightPx = playerTopHeight)
                        }
                        Box(Modifier.fillMaxWidth().height(500.dp).align(Alignment.BottomCenter).testTag("image_box")) {
                            ImageChromeLayout(
                                loadingIsTopLine = false,
                                topBar = { ImageTopBar(longName, false, {}, {}, false, {}, {}) },
                                loadingIndicator = {},
                                topOverlay = { ImageOverlayHost(ImageOverlay.Next, applyTopOffset = false) },
                            )
                        }
                    }
                }
            }
        }
        listOf(1.5f, 2.0f).forEach { scale ->
            composeRule.runOnIdle { fontScale = scale }
            composeRule.waitForIdle()
            val playerBar = composeRule.onNodeWithTag("player_top_island").fetchSemanticsNode().boundsInRoot
            val playerPill = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot
            val imageBar = composeRule.onNodeWithTag("image_top_island").fetchSemanticsNode().boundsInRoot
            val imagePill = composeRule.onNodeWithTag("image_feedback_pill").fetchSemanticsNode().boundsInRoot
            assertTrue("player pill must clear bar at fontScale=$scale", playerPill.top >= playerBar.bottom)
            assertTrue("image pill must clear bar at fontScale=$scale", imagePill.top >= imageBar.bottom)
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp")
    fun landscapeShortHeightKeepsTopPillClearWhenControlsVisibleAndHidden() {
        var visible by mutableStateOf(true)
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    PlayerScreenChromeLayout(
                        overlayState = PlayerOverlayUiState(overlay = PlayerOverlay.Next),
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        topChrome = { PlayerTopChrome("video.mp4", visible) {} },
                        bottomChrome = {},
                        settingsModal = {},
                    )
                }
            }
        }
        dispatchInsets(top = 24, left = 48, right = 32, status = 24)
        assertTopSafeCenteredBelow("player_frame", "player_top_island", "player_feedback_pill", 48, 32)
        val visiblePillTop = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        composeRule.runOnIdle { visible = false }
        composeRule.waitForIdle()
        assertTopSafeCenteredBelow("player_frame", null, "player_feedback_pill", 48, 32)
        val hiddenPillTop = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        assertEquals("top pill must stay at the same Y when top bar hides", visiblePillTop, hiddenPillTop, 0.5f)
    }

    @Test fun largeFontTopPillStaysFixedWhenPlayerAndImageTopBarsHide() {
        val longName = "very_long_media_filename_that_triggers_tall_top_bar_at_large_font_scales_2027.mp4"
        var visible by mutableStateOf(true)
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, 2.0f)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    val snackbarHostState = remember { SnackbarHostState() }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(500.dp).testTag("player_box")) {
                            PlayerScreenChromeLayout(
                                overlayState = PlayerOverlayUiState(overlay = PlayerOverlay.Next),
                                rippleEvent = null,
                                snackbarHostState = snackbarHostState,
                                topChrome = { PlayerTopChrome(longName, visible) {} },
                                bottomChrome = {},
                                settingsModal = {},
                            )
                        }
                        Box(Modifier.fillMaxWidth().height(500.dp).align(Alignment.BottomCenter).testTag("image_box")) {
                            ImageChromeLayout(
                                loadingIsTopLine = false,
                                topBar = {
                                    if (visible) ImageTopBar(longName, false, {}, {}, false, {}, {})
                                },
                                loadingIndicator = {},
                                topOverlay = { ImageOverlayHost(ImageOverlay.Next, applyTopOffset = false) },
                            )
                        }
                    }
                }
            }
        }
        val playerBar = composeRule.onNodeWithTag("player_top_island").fetchSemanticsNode().boundsInRoot
        val playerVisibleTop = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        val imageBar = composeRule.onNodeWithTag("image_top_island").fetchSemanticsNode().boundsInRoot
        val imageVisibleTop = composeRule.onNodeWithTag("image_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        assertTrue("player pill must clear enlarged bar", playerVisibleTop >= playerBar.bottom)
        assertTrue("image pill must clear enlarged bar", imageVisibleTop >= imageBar.bottom)

        composeRule.runOnIdle { visible = false }
        composeRule.waitForIdle()
        val playerHiddenTop = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        val imageHiddenTop = composeRule.onNodeWithTag("image_feedback_pill").fetchSemanticsNode().boundsInRoot.top
        assertEquals("player pill must not shift when enlarged bar hides", playerVisibleTop, playerHiddenTop, 0.5f)
        assertEquals("image pill must not shift when enlarged bar hides", imageVisibleTop, imageHiddenTop, 0.5f)
    }

    @Test fun speedPillClearsHorizontalCutoutAndTopBar() {
        composeRule.setContent {
            MaterialTheme {
                var topBarHeight by remember { mutableIntStateOf(0) }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraTopRow("video.mp4", true, onHeightChanged = { topBarHeight = it }) {}
                    AuroraSpeedPill(2f, controlsVisible = true, topBarHeightPx = topBarHeight)
                }
            }
        }
        dispatchInsets(top = 40, left = 56, right = 36, status = 40)
        assertTopSafeCenteredBelow("player_frame", "player_top_island", "player_speed_pill", 56, 36)
    }

    @Test fun sideLevelAnchorsEdgesClearsCutoutsAndOmitsLiveRegion() {
        var overlay by mutableStateOf<PlayerOverlay>(PlayerOverlay.Volume(60))
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    AuroraPill(overlay)
                }
            }
        }
        dispatchInsets(left = 48, right = 36)
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val volNode = composeRule.onNodeWithTag("player_side_level").fetchSemanticsNode()
        assertTrue("volume stays on right half", volNode.boundsInRoot.center.x > frame.center.x)
        assertTrue("volume clears right cutout", volNode.boundsInRoot.right <= frame.right - 36)
        assertNull("side level must not spam TalkBack", volNode.config.getOrNull(SemanticsProperties.LiveRegion))

        composeRule.runOnIdle { overlay = PlayerOverlay.Brightness(40) }
        composeRule.waitForIdle()
        val briNode = composeRule.onNodeWithTag("player_side_level").fetchSemanticsNode()
        assertTrue("brightness stays on left half", briNode.boundsInRoot.center.x < frame.center.x)
        assertTrue("brightness clears left cutout", briNode.boundsInRoot.left >= frame.left + 48)
        assertNull("side level must not spam TalkBack", briNode.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test fun playerFeedbackLayerAllowsSpeedAndVolumeOrBoundarySimultaneously() {
        var overlayState by mutableStateOf(
            PlayerOverlayUiState(speedMultiplier = 2f, overlay = PlayerOverlay.Volume(70)),
        )
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                Box(Modifier.fillMaxSize()) {
                    PlayerFeedbackLayer(
                        overlayState = overlayState,
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        controlsVisible = true,
                        topBarHeightPx = 120,
                    )
                }
            }
        }
        composeRule.onNodeWithTag("player_speed_pill").assertExists()
        composeRule.onNodeWithTag("player_side_level").assertExists()

        composeRule.runOnIdle {
            overlayState = PlayerOverlayUiState(speedMultiplier = 2f, overlay = PlayerOverlay.NoNext)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player_speed_pill").assertExists()
        composeRule.onNodeWithTag("player_feedback_pill").assertExists()
    }

    @Test fun playerSnackbarClearsVisibleBottomChromeAndNavBar() {
        var bottomVisible by mutableStateOf(true)
        var bottomHeightPx by mutableIntStateOf(200)
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) { snackbarHostState.showSnackbar("test") }
                Box(Modifier.fillMaxSize().testTag("player_frame")) {
                    PlayerFeedbackLayer(
                        overlayState = PlayerOverlayUiState(),
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        bottomChromeVisible = bottomVisible,
                        bottomChromeHeightPx = bottomHeightPx,
                    )
                }
            }
        }
        dispatchInsets(navBottom = 60)
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val visibleSnackbar = composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "snackbar bottom (${visibleSnackbar.bottom}) must clear bottom chrome top (${frame.bottom - 200})",
            visibleSnackbar.bottom <= frame.bottom - 200 + 1f,
        )

        composeRule.runOnIdle {
            bottomVisible = false
            bottomHeightPx = 0
        }
        composeRule.waitForIdle()
        val hiddenSnackbar = composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "snackbar bottom (${hiddenSnackbar.bottom}) must clear navBar (${frame.bottom - 60})",
            hiddenSnackbar.bottom <= frame.bottom - 60 + 1f,
        )
    }

    @Test fun imageLoadingUsesTopLineWhenThumbnailOrFullDecodeActiveAndFailureUsesCard() {
        var hasThumbnail by mutableStateOf(true)
        var isDecodingFull by mutableStateOf(false)
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().testTag("image_frame")) {
                    ImageLoadingIndicator(
                        hasThumbnail = hasThumbnail,
                        isDecodingFull = isDecodingFull,
                        controlsVisible = true,
                        topBarHeightPx = 120,
                    )
                    ImageLoadFailedCard(onRetry = {}, modifier = Modifier.align(Alignment.Center))
                }
            }
        }
        val frame = composeRule.onNodeWithTag("image_frame").fetchSemanticsNode().boundsInRoot
        val indicator = composeRule.onNodeWithTag("image_loading_indicator").fetchSemanticsNode().boundsInRoot
        assertTrue("top line must stay near top", indicator.bottom < frame.center.y)
        composeRule.onNodeWithTag("image_loading_spinner").assertDoesNotExist()
        composeRule.onNodeWithTag("image_load_failed_card").assertExists()

        composeRule.runOnIdle {
            hasThumbnail = false
            isDecodingFull = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("image_loading_indicator").assertExists()
        composeRule.onNodeWithTag("image_loading_spinner").assertDoesNotExist()
    }

    private fun placedByTag(tag: String) =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }

    private fun assertTopPillsPlacement(expectSpeedPlaced: Boolean, expectTransientPlaced: Boolean) {
        val frame = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        val topBar = composeRule.onNodeWithTag("player_top_island").fetchSemanticsNode().boundsInRoot
        val snackbar = composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot
        val progress = composeRule.onNodeWithTag("player_aurora_progress_zone").fetchSemanticsNode().boundsInRoot
        val placedSpeeds = placedByTag("player_speed_pill")
        assertEquals(if (expectSpeedPlaced) 1 else 0, placedSpeeds.size)
        if (expectSpeedPlaced) {
            val speed = placedSpeeds.first().boundsInRoot
            assertTrue("speed (${speed.top}) >= topBar (${topBar.bottom})", speed.top >= topBar.bottom - 0.5f)
            assertTrue("speed (${speed.bottom}) <= midline (${frame.center.y})", speed.bottom <= frame.center.y + 0.5f)
            assertTrue("speed (${speed.bottom}) <= snackbar (${snackbar.top})", speed.bottom <= snackbar.top + 0.5f)
            assertTrue("speed (${speed.bottom}) <= progress (${progress.top})", speed.bottom <= progress.top + 0.5f)
        }
        val placedTransients = placedByTag("player_feedback_pill")
        assertEquals(if (expectTransientPlaced) 1 else 0, placedTransients.size)
        if (expectTransientPlaced) {
            val transient = placedTransients.first().boundsInRoot
            val info = "frame=$frame topBar=$topBar transient=$transient snackbar=$snackbar progress=$progress"
            assertTrue("transient must clear top bar: $info", transient.top >= topBar.bottom - 0.5f)
            if (expectSpeedPlaced) {
                val speed = placedSpeeds.first().boundsInRoot
                assertTrue("transient must stack below speed: $info speed=$speed", transient.top >= speed.bottom - 0.5f)
            }
            assertTrue("transient must not cross midline: $info", transient.bottom <= frame.center.y + 0.5f)
            assertTrue("transient must not overlap snackbar: $info", transient.bottom <= snackbar.top + 0.5f)
            assertTrue("transient must not overlap progress: $info", transient.bottom <= progress.top + 0.5f)
        }
    }

    private fun assertNarrowShortProductionChrome(
        windowWidth: Dp,
        fontScale: Float,
        expectSpeedPlaced: Boolean,
        expectTransientPlaced: Boolean,
    ) {
        val vm = mockk<PlayerViewModel>(relaxed = true)
        val player = mockk<ExoPlayer>(relaxed = true)
        every { vm.currentPosition } returns MutableStateFlow(10_000L)
        every { vm.seekPresentation } returns MutableStateFlow(SeekPresentation())
        every { vm.uiState } returns MutableStateFlow(PlayerUiState(playbackSpeed = 1f))
        var overlay by mutableStateOf<PlayerOverlay?>(PlayerOverlay.Orientation(OrientationMode.FULLSCREEN))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val scaled = Density(composeRule.density.density, fontScale)
            CompositionLocalProvider(LocalDensity provides scaled) {
                MaterialTheme {
                    val snackbarHostState = remember { SnackbarHostState() }
                    LaunchedEffect(Unit) { snackbarHostState.showTrashUndoSnackbar("trash", "undo") }
                    Box(Modifier.size(windowWidth, 360.dp).testTag("player_frame")) {
                        PlayerScreenChromeLayout(
                            overlayState = PlayerOverlayUiState(speedMultiplier = 2f, overlay = overlay),
                            rippleEvent = null,
                            snackbarHostState = snackbarHostState,
                            topChrome = { PlayerTopChrome("very_long_video_filename_2027.mp4", true) {} },
                            bottomChrome = {
                                PlayerBottomChrome(
                                    resolveAuroraChromeVisibility(showControls = true, SeekSource.NONE),
                                    60_000L, true, {}, {}, {}, {}, null, null, false, {}, {}, {}, vm, player,
                                )
                            },
                            settingsModal = {},
                        )
                    }
                }
            }
        }
        val d = composeRule.density.density
        dispatchInsets(
            top = (48f * d).toInt(), left = 16, right = 16,
            status = (48f * d).toInt(), navBottom = (24f * d).toInt(),
        )
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        val speedCenterBefore = placedByTag("player_speed_pill").firstOrNull()?.boundsInRoot?.center?.x
        assertTopPillsPlacement(expectSpeedPlaced, expectTransientPlaced)
        composeRule.runOnIdle { overlay = PlayerOverlay.Brightness(40) }
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.runOnIdle { overlay = null }
        composeRule.mainClock.advanceTimeBy(40L)
        val placedAfter = placedByTag("player_speed_pill")
        assertEquals(if (expectSpeedPlaced) 1 else 0, placedAfter.size)
        if (expectSpeedPlaced) {
            val speedAfter = placedAfter.first().boundsInRoot
            val snackbar = composeRule.onNodeWithTag("player_snackbar_host").fetchSemanticsNode().boundsInRoot
            assertEquals("speed pill center.x must stay constant", speedCenterBefore!!, speedAfter.center.x, 1f)
            assertTrue("speed pill must stay clear of snackbar", speedAfter.bottom <= snackbar.top + 0.5f)
        }
    }

    @Test fun playerScreenChromeLayoutCoversAllPlacementBranches() {
        var containerHeight by mutableStateOf(600.dp)
        var overlayState by mutableStateOf(PlayerOverlayUiState(speedMultiplier = 2f, overlay = PlayerOverlay.Next))
        val topBarDp = 56.dp
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                val snackbarHostState = remember { SnackbarHostState() }
                Box(Modifier.size(360.dp, containerHeight).testTag("player_frame")) {
                    PlayerScreenChromeLayout(
                        overlayState = overlayState,
                        rippleEvent = null,
                        snackbarHostState = snackbarHostState,
                        topChrome = { Box(Modifier.fillMaxWidth().height(topBarDp).testTag("top_spacer")) },
                        bottomChrome = {},
                        settingsModal = {},
                    )
                }
            }
        }
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        val d = composeRule.density.density
        val speedH = composeRule.onNodeWithTag("player_speed_pill").fetchSemanticsNode().boundsInRoot.height
        val transientH = composeRule.onNodeWithTag("player_feedback_pill").fetchSemanticsNode().boundsInRoot.height
        val topAnchorY = topBarDp.value * d + 8f * d
        val stackGap = 6f * d
        fun setHeightForAvailable(availablePx: Float) {
            val next = ((2f * (topAnchorY + availablePx)) / d).dp
            composeRule.runOnIdle { Snapshot.withMutableSnapshot { containerHeight = next } }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        fun assertCounts(speed: Int, transient: Int, label: String) {
            assertEquals("$label speed", speed, placedByTag("player_speed_pill").size)
            assertEquals("$label transient", transient, placedByTag("player_feedback_pill").size)
        }
        // 1. Both fit at exact boundary (height == available).
        setHeightForAvailable(speedH + stackGap + transientH)
        assertCounts(1, 1, "both exact fit")
        val frameBoth = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        assertEquals(frameBoth.center.y, placedByTag("player_feedback_pill").first().boundsInRoot.bottom, 1f)
        // 2. Only speed fits at exact boundary.
        setHeightForAvailable(speedH)
        assertCounts(1, 0, "speed exact fit")
        val frameSpeed = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        assertEquals(frameSpeed.center.y, placedByTag("player_speed_pill").first().boundsInRoot.bottom, 1f)
        // 3. Neither fits (budget < speedH and budget == 0) when both present.
        setHeightForAvailable(speedH - 1f)
        assertCounts(0, 0, "both overflow")
        setHeightForAvailable(0f)
        assertCounts(0, 0, "zero budget")
        // 4. Single speed exact fit vs overflow (wait for transient exit fade).
        composeRule.runOnIdle {
            Snapshot.withMutableSnapshot { overlayState = PlayerOverlayUiState(speedMultiplier = 2f) }
        }
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.waitForIdle()
        setHeightForAvailable(speedH)
        assertCounts(1, 0, "single speed exact fit")
        setHeightForAvailable(speedH - 1f)
        assertCounts(0, 0, "single speed overflow")
        // 5. Single transient exact fit vs overflow (wait for speed exit fade).
        composeRule.runOnIdle {
            Snapshot.withMutableSnapshot { overlayState = PlayerOverlayUiState(overlay = PlayerOverlay.Next) }
        }
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.waitForIdle()
        setHeightForAvailable(transientH)
        assertCounts(0, 1, "single transient exact fit")
        val frameTransient = composeRule.onNodeWithTag("player_frame").fetchSemanticsNode().boundsInRoot
        assertEquals(frameTransient.center.y, placedByTag("player_feedback_pill").first().boundsInRoot.bottom, 1f)
        setHeightForAvailable(transientH - 1f)
        assertCounts(0, 0, "single transient overflow")
    }

    @Test
    @Config(qualifiers = "w320dp-h360dp")
    fun narrowShort320Font150ProductionChromeSkipsTopPillsToProtectBottomAndMidline() =
        assertNarrowShortProductionChrome(320.dp, 1.5f, expectSpeedPlaced = false, expectTransientPlaced = false)

    @Test
    @Config(qualifiers = "w320dp-h360dp")
    fun narrowShort320Font200ProductionChromeSkipsTopPillsToProtectBottomAndMidline() =
        assertNarrowShortProductionChrome(320.dp, 2.0f, expectSpeedPlaced = false, expectTransientPlaced = false)

    @Test
    @Config(qualifiers = "w360dp-h360dp")
    fun narrowShort360Font150ProductionChromeSkipsTopPillsToProtectBottomAndMidline() =
        assertNarrowShortProductionChrome(360.dp, 1.5f, expectSpeedPlaced = false, expectTransientPlaced = false)

    @Test
    @Config(qualifiers = "w360dp-h360dp")
    fun narrowShort360Font200ProductionChromeSkipsTopPillsToProtectBottomAndMidline() =
        assertNarrowShortProductionChrome(360.dp, 2.0f, expectSpeedPlaced = false, expectTransientPlaced = false)

    @Test fun imageLoadingSpinnerResetsDelayWhenSlotChanges() {
        var slotKey by mutableStateOf(ImageSlotKey(1L, 1L))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                ImageLoadingIndicator(
                    hasThumbnail = false,
                    isDecodingFull = false,
                    controlsVisible = false,
                    topBarHeightPx = 0,
                    slotKey = slotKey,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithTag("image_loading_spinner").assertExists()

        composeRule.runOnIdle { slotKey = ImageSlotKey(2L, 2L) }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("image_loading_spinner").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(249L)
        composeRule.onNodeWithTag("image_loading_spinner").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(20L)
        composeRule.onNodeWithTag("image_loading_spinner").assertExists()
    }
}

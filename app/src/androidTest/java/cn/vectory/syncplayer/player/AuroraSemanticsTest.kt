package cn.vectory.syncplayer.player

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.VideoQueue
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuroraSemanticsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun createViewModel(): PlayerViewModel {
        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        coEvery { userPrefs.getVolumeBalance() } returns false
        coEvery { userPrefs.getQuickRecycle() } returns true
        val queue = mockk<VideoQueue>()
        every { queue.consumeIds(any()) } returns emptyList()
        every { queue.getIds() } returns emptyList()
        return PlayerViewModel(
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            videoRepository = mockk<VideoRepository>(relaxed = true),
            playbackRepository = mockk<PlaybackRepository>(relaxed = true),
            userPrefs = userPrefs,
            videoQueue = queue,
            playbackUndo = mockk<PlaybackUndo>(relaxed = true),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun settingsPanelTracksWindowHeightAndKeepsLastActionReachable() {
        var heightPx by mutableIntStateOf(300)
        composeRule.setContent {
            val window = LocalWindowInfo.current
            val resized = object : WindowInfo by window {
                override val containerSize: IntSize
                    get() = IntSize(window.containerSize.width, heightPx)
            }
            CompositionLocalProvider(LocalWindowInfo provides resized) {
                AuroraSettingsModal(
                    visible = true,
                    isFullscreen = false,
                    showControls = true,
                    videoId = 1L,
                    playbackSpeed = 1f,
                    isTrashed = false,
                    errorSequence = null,
                    onDismiss = {},
                    onDirectionChange = {},
                    onSpeedChange = {},
                    onToggleTrash = { false },
                    onTrashSucceeded = {},
                )
            }
        }
        val panel = composeRule.onNodeWithTag("player_aurora_settings_panel")
        assertEquals(240, panel.fetchSemanticsNode().size.height)
        composeRule.runOnIdle { heightPx = 200 }
        assertEquals(160, panel.fetchSemanticsNode().size.height)
        composeRule.onNodeWithTag("player_aurora_recycle_action").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `settings panel exposes structural tags radios and synchronous recycle guard`() {
        var recycleCalls = 0
        var visible by mutableStateOf(true)
        composeRule.setContent {
            MaterialTheme {
                AuroraSettingsModal(
                    visible = visible,
                    isFullscreen = false,
                    showControls = true,
                    videoId = 1L,
                    playbackSpeed = 1f,
                    isTrashed = false,
                    errorSequence = null,
                    onDismiss = { visible = false },
                    onDirectionChange = {},
                    onSpeedChange = {},
                    onToggleTrash = { recycleCalls += 1; true },
                    onTrashSucceeded = {},
                )
            }
        }

        composeRule.onNodeWithTag("player_aurora_settings_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("player_aurora_recycle_action").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("player_aurora_recycle_action").performClick()
        composeRule.onNodeWithTag("player_aurora_recycle_action").performClick()
        composeRule.onAllNodesWithTag("player_aurora_radio").assertCountEquals(5)
        assertEquals(1, recycleCalls)
    }

    @Test
    fun `back closes the settings panel`() {
        var dismissCalls = 0
        var visible by mutableStateOf(true)
        composeRule.setContent {
            MaterialTheme {
                AuroraSettingsModal(
                    visible = visible,
                    isFullscreen = false,
                    showControls = true,
                    videoId = 1L,
                    playbackSpeed = 1f,
                    isTrashed = false,
                    errorSequence = null,
                    onDismiss = {
                        dismissCalls += 1
                        visible = false
                    },
                    onDirectionChange = {},
                    onSpeedChange = {},
                    onToggleTrash = { false },
                    onTrashSucceeded = {},
                )
            }
        }

        composeRule.activity.onBackPressedDispatcher.onBackPressed()

        // The handler is enabled only while the panel is visible and dismisses
        // the panel rather than delegating Back to the hosting activity.
        assertEquals(1, dismissCalls)
    }

    @Test
    fun `progress variants expose tagged two-action semantics`() {
        val viewModel = createViewModel()
        viewModel.updatePlaybackProgress(position = 12_000L, duration = 60_000L)
        var variant by mutableStateOf(ProgressVariant.ACTIVE)
        composeRule.setContent {
            MaterialTheme {
                when (variant) {
                    ProgressVariant.ACTIVE -> AuroraProgressZone(
                        viewModel = viewModel,
                        exoPlayer = mockk(relaxed = true),
                        durationMs = 60_000L,
                    )

                    ProgressVariant.MINIMIZED -> AuroraMinimizedProgressBar(
                        viewModel = viewModel,
                        durationMs = 60_000L,
                        onSeekBy = {},
                    )
                }
            }
        }
        val activeActions = composeRule
            .onNodeWithTag("player_aurora_progress_zone")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        assertEquals(2, activeActions.size)

        composeRule.runOnIdle {
            variant = ProgressVariant.MINIMIZED
        }
        val minimizedActions = composeRule
            .onNodeWithTag("player_aurora_minimized_progress")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        assertEquals(2, minimizedActions.size)
    }

    @Test
    fun `progress pointer cancel rolls back without committing an ExoPlayer seek`() {
        val viewModel = createViewModel()
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        viewModel.updatePlaybackProgress(position = 8_000L, duration = 60_000L)
        composeRule.setContent {
            MaterialTheme {
                AuroraProgressZone(
                    viewModel = viewModel,
                    exoPlayer = exoPlayer,
                    durationMs = 60_000L,
                )
            }
        }

        composeRule.onNodeWithTag("player_aurora_progress_zone").performTouchInput {
            down(center)
            moveBy(Offset(8f, 16f))
            cancel()
        }

        assertEquals(8_000L, viewModel.currentPosition.value)
        assertEquals(-1L, viewModel.uiState.value.seekTarget)
        assertEquals(false, viewModel.progressScrubState.value.isActive)
        verify(exactly = 0) { exoPlayer.seekTo(any<Long>()) }
    }

    @Test
    fun `progress pointer up commits exactly one ExoPlayer seek`() {
        val viewModel = createViewModel()
        val exoPlayer = mockk<ExoPlayer>(relaxed = true)
        every { exoPlayer.currentPosition } returns 8_000L
        viewModel.updatePlaybackProgress(position = 8_000L, duration = 60_000L)
        composeRule.setContent {
            MaterialTheme {
                AuroraProgressZone(
                    viewModel = viewModel,
                    exoPlayer = exoPlayer,
                    durationMs = 60_000L,
                )
            }
        }

        val inset = with(composeRule.density) { 12.dp.roundToPx() }
        val zone = composeRule.onNodeWithTag("player_aurora_progress_zone")
        val bounds = zone.fetchSemanticsNode().boundsInRoot
        val track = composeRule.onNodeWithTag("player_aurora_progress_track").fetchSemanticsNode().boundsInRoot
        assertEquals(inset.toFloat(), track.left - bounds.left, 0.5f)
        assertEquals(inset.toFloat(), bounds.right - track.right, 0.5f)
        zone.performTouchInput {
            down(center)
            moveBy(Offset(inset - center.x, 0f))
            up()
        }

        assertEquals(false, viewModel.progressScrubState.value.isActive)
        verify(exactly = 1) { exoPlayer.seekTo(any<Long>()) }
        verify { exoPlayer.seekTo(0L) }
    }

    @Test
    fun speedPillIsCenteredAboveTheVideoMidpointAndBelowTheTitle() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxWidth().height(280.dp).testTag("video_frame")) {
                    AuroraTopRow("video", true) {}
                    AuroraSpeedPill(2f)
                }
            }
        }
        val title = composeRule.onNodeWithTag("player_top_island").fetchSemanticsNode().boundsInRoot
        val pill = composeRule.onNodeWithTag("player_speed_pill").fetchSemanticsNode().boundsInRoot
        val frame = composeRule.onNodeWithTag("video_frame").fetchSemanticsNode().boundsInRoot
        assertEquals(frame.center.x, pill.center.x, 1f)
        org.junit.Assert.assertTrue(title.width < frame.width * 0.8f)
        org.junit.Assert.assertTrue(pill.top > title.bottom)
        org.junit.Assert.assertTrue(pill.bottom < title.top + 140f * composeRule.density.density)
    }
}

private enum class ProgressVariant {
    ACTIVE,
    MINIMIZED,
}

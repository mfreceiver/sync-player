package cn.vectory.syncplayer.player

import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.queue.VideoQueue
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuroraSeekLifecycleTest {

    @Test
    fun `cancel scrub preserves committed position and target`() = runBlocking {
        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        coEvery { userPrefs.getVolumeBalance() } returns false
        coEvery { userPrefs.getQuickRecycle() } returns true
        val queue = mockk<VideoQueue>()
        every { queue.consumeIds(any()) } returns emptyList()
        every { queue.getIds() } returns emptyList()
        val viewModel = PlayerViewModel(
            savedStateHandle = SavedStateHandle(),
            videoRepository = mockk<VideoRepository>(relaxed = true),
            playbackRepository = mockk<PlaybackRepository>(relaxed = true),
            userPrefs = userPrefs,
            videoQueue = queue,
            playbackUndo = mockk<PlaybackUndo>(relaxed = true),
            ioDispatcher = Dispatchers.Unconfined,
        )
        viewModel.updatePlaybackProgress(8_000L, 60_000L)
        viewModel.onProgressScrubStarted(8_000L)
        viewModel.onProgressScrubChanged(25_000L, factor = 0.1f, isFineMode = true)
        viewModel.onProgressScrubCancelled()

        assertEquals(8_000L, viewModel.currentPosition.value)
        assertEquals(-1L, viewModel.uiState.value.seekTarget)
    }
}

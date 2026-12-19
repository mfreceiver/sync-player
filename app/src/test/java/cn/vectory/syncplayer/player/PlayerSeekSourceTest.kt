package cn.vectory.syncplayer.player

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import cn.vectory.syncplayer.NoOpTestApp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerSeekSourceTest {

    @Test
    fun `no seek in flight resolves to NONE`() {
        assertEquals(SeekSource.NONE, resolveSeekSource(isUserSeeking = false, isGestureSeeking = false))
    }

    @Test
    fun `a progress-bar scrub resolves to PROGRESS_BAR`() {
        assertEquals(SeekSource.PROGRESS_BAR, resolveSeekSource(isUserSeeking = true, isGestureSeeking = false))
    }

    @Test
    fun `a gesture seek resolves to GESTURE`() {
        assertEquals(SeekSource.GESTURE, resolveSeekSource(isUserSeeking = false, isGestureSeeking = true))
    }

    @Test
    fun `a progress-bar scrub wins over a concurrent gesture seek`() {
        assertEquals(SeekSource.PROGRESS_BAR, resolveSeekSource(isUserSeeking = true, isGestureSeeking = true))
    }
}

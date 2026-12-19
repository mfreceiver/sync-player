package cn.vectory.syncplayer.player

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.NoOpTestApp
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins what [PlayerWindowEffect] does to the window brightness. The gesture listener writes
 * `window.attributes.screenBrightness`; the effect owns the window and must hand it back the
 * way it found it — including "no override", which is how the player is normally entered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class PlayerWindowEffectTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val exoPlayer: ExoPlayer = mockk(relaxed = true)
    private val viewModel: PlayerViewModel = mockk(relaxed = true)
    private var inPlayer by mutableStateOf(true)

    @Before
    fun setUp() {
        every { exoPlayer.currentPosition } returns 0L
        every { exoPlayer.duration } returns 0L
    }

    @Test
    fun `leaving the player clears a brightness override when the window had none at entry`() {
        // No override at entry is the normal state: the brightness follows the system setting.
        onActivity { assertEquals(NO_OVERRIDE, it.window.attributes.screenBrightness) }
        enterPlayer()

        brightnessGesture(0.4f)
        onActivity { assertEquals(0.4f, it.window.attributes.screenBrightness) }

        leavePlayer()

        onActivity { assertEquals(NO_OVERRIDE, it.window.attributes.screenBrightness) }
    }

    @Test
    fun `leaving the player restores the brightness override the window had at entry`() {
        onActivity { setWindowBrightness(it, 0.8f) }
        enterPlayer()

        brightnessGesture(0.4f)
        leavePlayer()

        onActivity { assertEquals(0.8f, it.window.attributes.screenBrightness) }
    }

    @Test
    fun `leaving the player without a brightness gesture leaves the window untouched`() {
        enterPlayer()

        leavePlayer()

        onActivity { assertEquals(NO_OVERRIDE, it.window.attributes.screenBrightness) }
    }

    private fun enterPlayer() {
        composeRule.setContent {
            if (inPlayer) {
                val activity = composeRule.activity
                val gestureView = androidx.compose.runtime.remember { GesturePlayerView(activity) }
                PlayerWindowEffect(
                    activity = activity,
                    window = activity.window,
                    viewModel = viewModel,
                    exoPlayer = exoPlayer,
                    gestureView = gestureView,
                    currentMediaId = { 7L },
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun leavePlayer() {
        inPlayer = false
        composeRule.waitForIdle()
    }

    /** Writes an override the same way the gesture listener does. */
    private fun brightnessGesture(value: Float) {
        onActivity { setWindowBrightness(it, value) }
        composeRule.waitForIdle()
    }

    private fun setWindowBrightness(activity: Activity, value: Float) {
        val attrs = activity.window.attributes
        attrs.screenBrightness = value
        activity.window.attributes = attrs
    }

    private fun onActivity(block: (Activity) -> Unit) {
        composeRule.activityRule.scenario.onActivity(block)
    }

    private companion object {
        /** `WindowManager.LayoutParams` default: no window override, follow the system. */
        const val NO_OVERRIDE = -1f
    }
}

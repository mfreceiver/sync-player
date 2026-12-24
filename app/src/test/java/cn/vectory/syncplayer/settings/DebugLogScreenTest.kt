package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.debug.DebugLogger
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class DebugLogScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() {
        DebugLogger.clear()
        repeat(100) { DebugLogger.i("test", "entry $it") }
    }

    @After fun tearDown() = DebugLogger.clear()

    @Test fun filtersRemainVisibleWhenFollowingLogTail() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent { MaterialTheme { DebugLogScreen(onNavigateBack = {}) } }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.debug_log_level_all)).assertIsDisplayed()
        composeRule.onNodeWithText("entry 99").assertIsDisplayed()
    }
}

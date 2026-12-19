package cn.vectory.syncplayer.ui.components

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 返回守卫的行为契约：返回键连点两次只触发一次回调；置位先于回调执行；
 * 新建的 [NavigatingBackState] 从 false 开始。只断言调用次数与状态，不断言文案。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class NavigatingBackTopBarTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun doubleTapOnTheBackIconInvokesTheCallbackExactlyOnce() {
        var calls = 0
        lateinit var state: NavigatingBackState
        compose.setContent {
            MaterialTheme {
                val navigatingBack = rememberNavigatingBackState()
                state = navigatingBack
                NavigatingBackTopBar(title = {}, state = navigatingBack, onBack = { calls++ })
            }
        }
        // 定位节点用资源值；断言对象只有调用次数与状态。
        val backButton = compose.onNodeWithContentDescription(
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.common_back)
        )

        assertFalse(state.isNavigatingBack)
        backButton.assertIsEnabled()

        backButton.performClick()
        assertTrue(state.isNavigatingBack)
        assertEquals(1, calls)

        backButton.assertIsNotEnabled().performClick()
        assertEquals(1, calls)
        assertTrue(state.isNavigatingBack)
    }

    @Test
    fun freshStateStartsAtFalseAndSetsTheFlagBeforeRunningTheBlock() {
        val state = NavigatingBackState()
        assertFalse(state.isNavigatingBack)

        val flagSeenInsideBlock = mutableListOf<Boolean>()
        state.navigateBack { flagSeenInsideBlock += state.isNavigatingBack }
        state.navigateBack { flagSeenInsideBlock += state.isNavigatingBack }

        assertEquals(listOf(true), flagSeenInsideBlock)
        assertTrue(state.isNavigatingBack)
    }
}

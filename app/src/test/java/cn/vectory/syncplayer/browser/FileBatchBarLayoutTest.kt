package cn.vectory.syncplayer.browser

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The batch bar must keep its exit and primary actions reachable on a narrow
 * screen with a large font: no horizontal scrolling, the primary actions first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class FileBatchBarLayoutTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun showBar(width: Int, fontScale: Float, onExit: () -> Unit = {}) {
        val vm = mockk<FileBatchViewModel>(relaxed = true)
        every { vm.state } returns MutableStateFlow(FileBatchState())
        val item = BrowseItem(1L, "a.mp4", "a.mp4", false)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.width(width.dp).testTag("bar")) {
                            FileBatchBar(
                                setOf(1L), listOf(1L), listOf(item), {}, vm,
                                snackbarHostState = SnackbarHostState(), onExit = onExit,
                            )
                        }
                    }
                }
            }
        }
    }

    @Test fun narrowLargeFontKeepsExitAndPrimaryActionsReachable() {
        var exits = 0
        showBar(width = 280, fontScale = 2f, onExit = { exits++ })

        // Primary actions come first, so a wrap never pushes them off-screen.
        composeRule.onNodeWithText(context.getString(R.string.context_share)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.file_batch_trash)).assertIsDisplayed()

        val done = composeRule.onNodeWithText(context.getString(R.string.browser_selection_done))
        done.assertIsDisplayed().assertHasClickAction()
        done.assertHeightIsAtLeast(48.dp)
        done.assertWidthIsAtLeast(48.dp)
        done.performClick()
        composeRule.runOnIdle { assertEquals(1, exits) }
    }

    @Test fun barWrapsInsteadOfScrollingHorizontally() {
        showBar(width = 280, fontScale = 2f)
        composeRule.onNode(hasScrollAction()).assertDoesNotExist()
    }

    @Test fun clearSelectionDoesNotLeaveSelectionMode() {
        var changes = 0
        val vm = mockk<FileBatchViewModel>(relaxed = true)
        every { vm.state } returns MutableStateFlow(FileBatchState())
        composeRule.setContent {
            MaterialTheme {
                FileBatchBar(
                    setOf(1L), listOf(1L), emptyList(), { changes++ }, vm,
                    snackbarHostState = SnackbarHostState(),
                )
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.file_batch_clear)).performClick()
        composeRule.runOnIdle { assertEquals(1, changes) }
    }
}

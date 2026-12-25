package cn.vectory.syncplayer.browser

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowseInteractionComposeTest {
    @get:Rule val compose = createComposeRule()

    private val item = BrowseItem(7L, "sample.mp4", "sample.mp4", false)
    private val selection = FileSelectionUi().apply { visible = listOf(7L) }
    private val actions = mockk<FileContextMenuActions>(relaxed = true)
    private var menuOpened = 0
    private var menuDismissed = 0
    private lateinit var realContext: Context

    @OptIn(ExperimentalFoundationApi::class)
    private fun showBrowserItem(shareContext: Context? = null) {
        every { actions.observeRemovalScope(any()) } returns flowOf(RemovalScope())
        compose.setContent {
            realContext = LocalContext.current
            var showMenu by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            val snackbar = remember { SnackbarHostState() }
            MaterialTheme {
                SelectableFile(item, onMenu = { menuOpened++; showMenu = true }, state = selection) { longPress, _, _ ->
                    Box(Modifier.size(100.dp).testTag("file").combinedClickable(onClick = {}, onLongClick = longPress))
                }
                if (showMenu) {
                    FileContextMenuDialog(item, actions, onDismiss = { menuDismissed++; showMenu = false },
                        scope = scope, snackbarHostState = snackbar, context = shareContext ?: realContext,
                        onSelect = { selection.start(it) })
                }
            }
        }
    }

    @Test fun longPressOpensMenuThenSelectEntersAndExitClearsSelection() {
        showBrowserItem()
        compose.onNodeWithTag("file").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(1, menuOpened)
            assertFalse(selection.active)
        }
        compose.onNodeWithText(realContext.getString(R.string.browser_select_files)).performClick()
        compose.runOnIdle {
            assertEquals(1, menuDismissed)
            assertTrue(selection.active)
            assertEquals(setOf(7L), selection.value.selected)
        }
        compose.onNodeWithTag("file").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(1, menuOpened)
            assertTrue(selection.active)
            assertTrue(selection.value.selected.isEmpty())
            selection.clear()
            assertFalse(selection.active)
            assertTrue(selection.value.selected.isEmpty())
        }
    }

    @Test fun menuShareBuildsOneIntentAndLaunchesChooserOnce() {
        val shareContext = mockk<Context>(relaxed = true)
        every { shareContext.getString(any()) } returns "share"
        coEvery { actions.buildShareIntent(7L) } returns Intent(Intent.ACTION_SEND)
        showBrowserItem(shareContext)
        compose.onNodeWithTag("file").performTouchInput { longClick() }
        compose.onNodeWithText(realContext.getString(R.string.context_share)).performClick()
        compose.waitForIdle()
        coVerify(exactly = 1) { actions.buildShareIntent(7L) }
        verify(exactly = 1) { shareContext.startActivity(match { it.action == Intent.ACTION_CHOOSER }) }
        assertEquals(1, menuDismissed)
        assertFalse(selection.active)
    }
    @Test fun menuSharePreventsAnotherRequestWhilePreparingAndAllowsRetryAfterFailure() {
        val pending = CompletableDeferred<Intent?>()
        coEvery { actions.buildShareIntent(7L) } coAnswers { pending.await() }
        showBrowserItem()
        compose.onNodeWithTag("file").performTouchInput { longClick() }
        compose.onNodeWithText(realContext.getString(R.string.context_share)).performClick()
        compose.onNodeWithText(realContext.getString(R.string.share_preparing)).assertIsNotEnabled()
        coVerify(exactly = 1) { actions.buildShareIntent(7L) }
        compose.runOnIdle { pending.complete(null) }
        compose.onNodeWithTag("share_failure").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        assertEquals(0, menuDismissed)
        compose.onNodeWithText(realContext.getString(R.string.context_share)).assertIsFocused().performClick()
        compose.waitForIdle()
        coVerify(exactly = 2) { actions.buildShareIntent(7L) }
    }

}

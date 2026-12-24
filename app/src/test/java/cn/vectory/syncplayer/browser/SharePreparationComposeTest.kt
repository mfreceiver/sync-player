package cn.vectory.syncplayer.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.ui.util.SharePreparation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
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
class SharePreparationComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectionRefreshesItemsWhenTrashStateChangesWithoutIdChange() {
        var items by mutableStateOf(listOf(BrowseItem(7L, "sample", "sample", false)))
        lateinit var selection: FileSelectionUi
        compose.setContent { selection = rememberFileSelection(items) }
        compose.runOnIdle {
            selection.start(7L)
            items = listOf(items.single().copy(isTrashed = true))
        }
        compose.runOnIdle {
            assertEquals(setOf(7L), selection.value.selected)
            assertTrue(selection.items.single().isTrashed)
        }
    }

    @Test fun delayedPreparationRejectsRepeatedStartsAndAllowsRetryAfterCancellation() {
        val preparation = SharePreparation()
        val pending = CompletableDeferred<Unit>()
        val scope = CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        var calls = 0
        compose.runOnIdle {
            preparation.start(scope) { calls++; pending.await(); true }
            preparation.start(scope) { calls++; true }
            assertTrue(preparation.busy)
        }
        compose.runOnIdle {
            assertEquals(1, calls)
            preparation.cancel()
        }
        compose.runOnIdle {
            assertFalse(preparation.busy)
            preparation.start(scope) { calls++; true }
        }
        compose.runOnIdle {
            assertEquals(2, calls)
            assertFalse(preparation.busy)
            scope.cancel()
        }
    }
    @Test fun failedPreparationReportsFailureAndAllowsRetry() {
        val preparation = SharePreparation()
        val scope = CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        var calls = 0
        var failures = 0
        compose.runOnIdle {
            preparation.start(scope, onFailure = { failures++ }) { calls++; false }
        }
        compose.runOnIdle {
            assertFalse(preparation.busy)
            assertEquals(1, failures)
            preparation.start(scope, onFailure = { failures++ }) { calls++; true }
        }
        compose.runOnIdle {
            assertEquals(2, calls)
            assertEquals(1, failures)
            assertFalse(preparation.busy)
            scope.cancel()
        }
    }

}

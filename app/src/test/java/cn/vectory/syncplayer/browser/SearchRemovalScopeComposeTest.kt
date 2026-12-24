package cn.vectory.syncplayer.browser

import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.model.FolderStats
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SearchRemovalScopeComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun fileMenuGatesHardDeleteAndDispatchesTheSelectedIdOnce() {
        val actions = MenuActions()
        val callbacks = mutableListOf<Long>()
        val item = BrowseItem(7L, "notes.txt", "folder/notes.txt", false)
        compose.setContent {
            MaterialTheme {
                FileContextMenuDialog(
                    item = item,
                    actions = actions,
                    onDismiss = {},
                    scope = rememberCoroutineScope(),
                    snackbarHostState = remember { SnackbarHostState() },
                    onDeleted = { callbacks.add(it) },
                )
            }
        }

        val delete = compose.onNodeWithTag(MANUAL_REMOVAL_ACTION_TAG)
        delete.assertIsNotEnabled()
        assertEquals(0, callbacks.size)

        actions.scope.value = RemovalScope(RemovalOwnership.Protected, inSyncRoot = true)
        delete.assertDoesNotExist()
        assertEquals(0, callbacks.size)

        actions.scope.value = RemovalScope(RemovalOwnership.Standalone)
        delete.assertIsEnabled().performClick()
        assertEquals(listOf(7L), callbacks)
        assertEquals(emptyList<Long>(), actions.legacyFileDeletes)

        actions.scope.value = RemovalScope()
        delete.assertIsNotEnabled()
        assertEquals(1, callbacks.size)
    }

    @Test
    fun resolvingSyncFolderKeepsOneDialog() {
        val actions = MenuActions()
        val item = BrowseItem(null, "folder", "folder", true)
        compose.setContent {
            MaterialTheme { FolderContextMenuDialog(item, actions, onDismiss = {}) }
        }
        val dialog = compose.onNode(isDialog()).fetchSemanticsNode().id
        actions.scope.value = RemovalScope(RemovalOwnership.Protected, inSyncRoot = true)
        compose.onNodeWithTag(MANUAL_REMOVAL_ACTION_TAG).assertDoesNotExist()
        assertEquals(dialog, compose.onNode(isDialog()).fetchSemanticsNode().id)
        assertEquals(0, actions.preparations)
    }

    @Test
    fun folderMenuOnlyConfirmsItsPreparedSnapshot() {
        val actions = MenuActions()
        val item = BrowseItem(null, "folder", "folder", true)
        val snapshot = FolderRemovalSnapshot(item.relativePath, listOf(ManualRemovalTarget(
            VideoItemEntity(
                id = 7L, relativePath = "folder/notes.txt", fileName = "notes.txt", fileSize = 1,
            )
        )))
        actions.prepared = snapshot
        compose.setContent {
            MaterialTheme { FolderContextMenuDialog(item, actions, onDismiss = {}) }
        }

        val delete = compose.onNodeWithTag(MANUAL_REMOVAL_ACTION_TAG)
        delete.assertIsNotEnabled()
        assertEquals(0, actions.preparations)
        actions.scope.value = RemovalScope(RemovalOwnership.Protected)
        delete.assertDoesNotExist()
        assertEquals(0, actions.confirmed.size)

        actions.scope.value = RemovalScope(RemovalOwnership.Standalone)
        delete.assertIsEnabled().performClick()
        assertEquals(1, actions.preparations)
        assertEquals(listOf(snapshot), actions.confirmed)
        assertEquals(0, actions.legacyFolderDeletes)
        delete.assertIsNotEnabled()
    }

    private class MenuActions : FileContextMenuActions, FolderContextMenuActions {
        val scope = MutableStateFlow(RemovalScope())
        val legacyFileDeletes = mutableListOf<Long>()
        val confirmed = mutableListOf<FolderRemovalSnapshot>()
        var legacyFolderDeletes = 0
        var preparations = 0
        var prepared: FolderRemovalSnapshot? = null

        override fun observeRemovalScope(item: BrowseItem) = scope
        override fun updateStar(videoItemId: Long, star: Int) = Unit
        override fun toggleTrashed(videoItemId: Long) = Unit
        override fun deleteFile(videoItemId: Long) {
            legacyFileDeletes.add(videoItemId)
        }
        override fun isFileInBaseDir(relativePath: String) = scope.value.inSyncRoot
        override suspend fun buildShareIntent(videoItemId: Long): Intent? = null

        override fun markFolderRead(folderPath: String, read: Boolean) = Unit
        override fun deleteFolder(path: String) {
            legacyFolderDeletes++
        }
        override suspend fun prepareFolderRemoval(path: String): FolderRemovalSnapshot? {
            preparations++
            return prepared
        }
        override fun deleteFolder(snapshot: FolderRemovalSnapshot) {
            confirmed.add(snapshot)
        }
        override suspend fun getRecursiveFolderStats(folderPath: String) = FolderStats(0, 0, 0, 0)
    }
}
